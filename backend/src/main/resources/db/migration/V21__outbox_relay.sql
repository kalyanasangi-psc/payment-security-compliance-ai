-- Outbox relay, local transport (ADR-0002 local implementation, approved 2026-12-20). Domain events
-- written to outbox_event (V3) in the transaction of their state change are relayed to a queue and
-- consumed at least once, by idempotent consumers. Until the AWS increment the queue is this
-- PostgreSQL table; it keeps SQS semantics (message id, visibility lease with a receipt, receive
-- count, dead-letter) so the SQS adapter can replace it behind the same Java interface.
--
-- Write path enforced here, independently of the Java code:
--   * relay_outbox_claim hands out unrelayed events, oldest first, and leases each one (SKIP LOCKED),
--     so a second relay never claims an event another is publishing. No advisory lock: a session
--     could hold it and starve the relay without a trace (security review L2); the lease is enough.
--   * enqueue_event_messages copies tenant, type and envelope from the outbox row itself: a caller
--     names event ids only and can never put a tenant or an envelope of its choosing on a queue.
--     Only events under a live relay lease are enqueued or marked (security review M2), and the
--     primary key (queue, message_id) makes a re-publish a no-op.
--   * relay_outbox_mark records the publication; only relayed rows are ever purged.
--   * receive_event_messages leases due messages with a fresh receipt and counts the receive; a
--     message received 5 times without being deleted is dead-lettered and audited in its tenant.
--     delete, release and dead-letter need the current receipt, so a consumer whose lease ran out
--     cannot settle a message another consumer has received since.
--   * Messages of a tenant that is not active are neither received nor bound (as
--     evidence_upload_tenant, review 1.5b L2): they wait, uncounted, until it is active again.
--   * event_message_tenant is the only cross-tenant read for consumers: it returns the tenant of a
--     message the caller currently holds (receipt), which the system binding then uses.
--   * consumed_event is the consumers' idempotency ledger, written only by record_consumed_event in
--     the tenant transaction of the consumer's effect, and only for a message of that tenant the
--     caller holds on the consumer's queue (security review M1: a row naming another tenant's event
--     would otherwise suppress its delivery). A duplicate entry means the effect has committed.
--   * psc_app has no table privilege on event_message or consumed_event writes; on outbox_event it
--     keeps INSERT only (V3). It may call the definers: until the SQS increment moves the relay to a
--     role of its own, code running as psc_app could still mark an event it has claimed without
--     enqueuing it, or receive (and so count) other tenants' messages (identifiers only); recorded as
--     a residual risk in THREAT_MODEL TM-63.
--
-- Rollback (forward-only like V13-V20; a later migration would): DROP the functions, DROP TABLE
-- consumed_event and event_message, DROP the outbox_event policies, indexes and the relay column.
-- No domain, audit or tenant data changes; events not yet consumed are simply no longer delivered.

-- ---------- outbox_event: relay lease, partial indexes, owner policies for the relay definers ----------
ALTER TABLE outbox_event ADD COLUMN relay_claimed_until timestamptz;
CREATE INDEX outbox_event_unrelayed ON outbox_event (created_at, id) WHERE relayed_at IS NULL;
CREATE INDEX outbox_event_relayed ON outbox_event (relayed_at) WHERE relayed_at IS NOT NULL;
-- FORCE RLS binds the definers (owner) too. These policies reach every psc_owner definer, so the set
-- of definers that read or change outbox_event is pinned by SchemaGuardTest.
CREATE POLICY owner_relay_outbox ON outbox_event FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_mark_outbox ON outbox_event FOR UPDATE TO psc_owner USING (relayed_at IS NULL)
  WITH CHECK (true);
CREATE POLICY owner_purge_outbox ON outbox_event FOR DELETE TO psc_owner
  USING (relayed_at IS NOT NULL);

-- ---------- event_message: the local queue ----------
CREATE TABLE event_message (
  queue          text NOT NULL CHECK (queue ~ '^[a-z][a-z0-9_.-]{0,62}$'),
  message_id     uuid NOT NULL,
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  event_type     text NOT NULL,
  envelope       jsonb NOT NULL,
  enqueued_at    timestamptz NOT NULL DEFAULT now(),
  visible_at     timestamptz NOT NULL DEFAULT now(),
  receive_count  integer NOT NULL DEFAULT 0 CHECK (receive_count BETWEEN 0 AND 6),
  receipt        uuid,
  dead_at        timestamptz,
  dead_reason    text CHECK (dead_reason IN ('max_receives_exceeded', 'invalid_envelope')),
  PRIMARY KEY (queue, message_id),
  CHECK ((dead_at IS NULL) = (dead_reason IS NULL))
);
CREATE INDEX event_message_due ON event_message (queue, visible_at) WHERE dead_at IS NULL;
CREATE INDEX event_message_dead ON event_message (dead_at) WHERE dead_at IS NOT NULL;
ALTER TABLE event_message ENABLE ROW LEVEL SECURITY;
ALTER TABLE event_message FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON event_message
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY owner_event_messages ON event_message TO psc_owner USING (true) WITH CHECK (true);

-- ---------- consumed_event: the consumers' idempotency ledger ----------
CREATE TABLE consumed_event (
  consumer     text NOT NULL CHECK (consumer ~ '^[a-z][a-z0-9_.-]{0,62}$'),
  event_id     uuid NOT NULL,
  tenant_id    uuid NOT NULL REFERENCES tenant (id),
  consumed_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, tenant_id, event_id)
);
CREATE INDEX consumed_event_age ON consumed_event (consumed_at);
ALTER TABLE consumed_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE consumed_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON consumed_event
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY owner_purge_consumed ON consumed_event FOR DELETE TO psc_owner USING (true);
CREATE POLICY owner_read_consumed ON consumed_event FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_record_consumed ON consumed_event FOR INSERT TO psc_owner WITH CHECK (true);
-- Read in its own tenant only (RLS above); written only through record_consumed_event.
GRANT SELECT ON consumed_event TO psc_app;

-- ---------- Relay ----------
-- Unrelayed events, oldest first, leased for p_lease_seconds (5-300); an event under another relay's
-- lease is skipped, so concurrent relays claim disjoint events.
CREATE FUNCTION relay_outbox_claim(p_batch integer, p_lease_seconds integer)
RETURNS TABLE (event_id uuid, tenant_id uuid, event_type text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF p_lease_seconds IS NULL OR p_lease_seconds NOT BETWEEN 5 AND 300 THEN
    RAISE EXCEPTION 'psc:outbox_relay_lease';
  END IF;
  RETURN QUERY
    WITH due AS (
      SELECT o.id FROM outbox_event o
      WHERE o.relayed_at IS NULL
        AND (o.relay_claimed_until IS NULL OR o.relay_claimed_until < now())
      ORDER BY o.created_at, o.id
      LIMIT least(greatest(p_batch, 1), 500)
      FOR UPDATE SKIP LOCKED),
    claimed AS (
      UPDATE outbox_event o SET relay_claimed_until = now() + make_interval(secs => p_lease_seconds)
      FROM due WHERE o.id = due.id
      RETURNING o.id, o.tenant_id, o.event_type, o.created_at)
    SELECT c.id, c.tenant_id, c.event_type FROM claimed c ORDER BY c.created_at, c.id;
END $$;

-- Puts the named outbox events on a queue, copying tenant, type and envelope from the outbox rows;
-- returns how many messages are new (a re-publish of a message still on the queue adds none).
CREATE FUNCTION enqueue_event_messages(p_queue text, p_ids uuid[])
RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_count integer;
BEGIN
  IF p_queue IS NULL OR p_queue !~ '^[a-z][a-z0-9_.-]{0,62}$'
     OR coalesce(cardinality(p_ids), 0) > 500 THEN
    RAISE EXCEPTION 'psc:event_queue_batch';
  END IF;
  INSERT INTO event_message (queue, message_id, tenant_id, event_type, envelope)
    SELECT p_queue, o.id, o.tenant_id, o.event_type, o.envelope
    FROM outbox_event o WHERE o.id = ANY (coalesce(p_ids, '{}'))
      AND o.relayed_at IS NULL AND o.relay_claimed_until > now()
    ON CONFLICT (queue, message_id) DO NOTHING;
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

CREATE FUNCTION relay_outbox_mark(p_ids uuid[])
RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_count integer;
BEGIN
  IF coalesce(cardinality(p_ids), 0) > 500 THEN
    RAISE EXCEPTION 'psc:outbox_relay_batch';
  END IF;
  UPDATE outbox_event o SET relayed_at = now(), relay_claimed_until = NULL
    WHERE o.id = ANY (coalesce(p_ids, '{}')) AND o.relayed_at IS NULL
      AND o.relay_claimed_until > now();
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

-- ---------- Queue ----------
-- Leases up to p_batch due messages for p_visibility_seconds (5-900) with a fresh receipt. A message
-- already received 5 times is dead-lettered instead (audited in its tenant), as SQS moves it to the
-- DLQ after maxReceiveCount.
CREATE FUNCTION receive_event_messages(p_queue text, p_batch integer, p_visibility_seconds integer)
RETURNS TABLE (message_id uuid, tenant_id uuid, event_type text, envelope jsonb, receipt uuid,
  receive_count integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
BEGIN
  IF p_queue IS NULL OR p_queue !~ '^[a-z][a-z0-9_.-]{0,62}$'
     OR p_visibility_seconds IS NULL OR p_visibility_seconds NOT BETWEEN 5 AND 900 THEN
    RAISE EXCEPTION 'psc:event_queue_receive';
  END IF;
  FOR r IN
    SELECT m.message_id, m.tenant_id, m.event_type, m.receive_count
    FROM event_message m JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'
    WHERE m.queue = p_queue AND m.dead_at IS NULL AND m.visible_at <= now() AND m.receive_count >= 5
    ORDER BY m.visible_at
    LIMIT least(greatest(p_batch, 1), 100)
    FOR UPDATE OF m SKIP LOCKED
  LOOP
    -- A handler that outlived its lease may have committed after all (security review L4): then the
    -- message is done, not dead.
    IF EXISTS (SELECT 1 FROM consumed_event c WHERE c.consumer = p_queue
               AND c.tenant_id = r.tenant_id AND c.event_id = r.message_id) THEN
      DELETE FROM event_message m WHERE m.queue = p_queue AND m.message_id = r.message_id;
      CONTINUE;
    END IF;
    UPDATE event_message m SET dead_at = now(), dead_reason = 'max_receives_exceeded', receipt = NULL
      WHERE m.queue = p_queue AND m.message_id = r.message_id;
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'eventDeadLettered', 'failure', 'domain_event', r.message_id::text,
        jsonb_build_object('queue', p_queue, 'eventType', r.event_type,
          'reason', 'max_receives_exceeded', 'receives', r.receive_count, 'raisedBy', 'system'));
  END LOOP;

  RETURN QUERY
    WITH due AS (
      SELECT m.message_id FROM event_message m
      JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'
      WHERE m.queue = p_queue AND m.dead_at IS NULL AND m.visible_at <= now() AND m.receive_count < 5
      ORDER BY m.visible_at, m.enqueued_at, m.message_id
      LIMIT least(greatest(p_batch, 1), 100)
      FOR UPDATE OF m SKIP LOCKED),
    leased AS (
      UPDATE event_message m SET receive_count = m.receive_count + 1, receipt = gen_random_uuid(),
        visible_at = now() + make_interval(secs => p_visibility_seconds)
      FROM due WHERE m.queue = p_queue AND m.message_id = due.message_id
      RETURNING m.message_id, m.tenant_id, m.event_type, m.envelope, m.receipt, m.receive_count,
        m.enqueued_at)
    SELECT l.message_id, l.tenant_id, l.event_type, l.envelope, l.receipt, l.receive_count
    FROM leased l ORDER BY l.enqueued_at, l.message_id;
END $$;

-- The tenant of a message the caller currently holds (its receipt), for the system binding; null
-- otherwise. Returns the tenant id only.
CREATE FUNCTION event_message_tenant(p_queue text, p_message uuid, p_receipt uuid)
RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT m.tenant_id FROM event_message m
  JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'
  WHERE m.queue = p_queue AND m.message_id = p_message AND m.receipt = p_receipt
    AND m.dead_at IS NULL AND m.visible_at > now()
$$;

-- The consumer's ledger entry, in the bound tenant, for a message of that tenant the caller holds on
-- the consumer's queue (receipt); false when the entry exists already (the effect has committed).
CREATE FUNCTION record_consumed_event(p_consumer text, p_event uuid, p_receipt uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_count integer;
BEGIN
  IF v_tenant IS NULL OR NOT EXISTS (
      SELECT 1 FROM event_message m
      WHERE m.queue = p_consumer AND m.message_id = p_event AND m.tenant_id = v_tenant
        AND m.receipt = p_receipt AND m.dead_at IS NULL) THEN
    RAISE EXCEPTION 'psc:event_not_held';
  END IF;
  INSERT INTO consumed_event (consumer, event_id, tenant_id) VALUES (p_consumer, p_event, v_tenant)
    ON CONFLICT (consumer, tenant_id, event_id) DO NOTHING;
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count = 1;
END $$;

CREATE FUNCTION delete_event_message(p_queue text, p_message uuid, p_receipt uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  DELETE FROM event_message m
    WHERE m.queue = p_queue AND m.message_id = p_message AND m.receipt = p_receipt
      AND m.dead_at IS NULL;
  RETURN FOUND;
END $$;

-- Makes a held message visible again after p_delay_seconds (0-900), as a visibility-timeout change.
CREATE FUNCTION release_event_message(p_queue text, p_message uuid, p_receipt uuid,
  p_delay_seconds integer)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF p_delay_seconds IS NULL OR p_delay_seconds NOT BETWEEN 0 AND 900 THEN
    RAISE EXCEPTION 'psc:event_queue_release';
  END IF;
  UPDATE event_message m SET visible_at = now() + make_interval(secs => p_delay_seconds), receipt = NULL
    WHERE m.queue = p_queue AND m.message_id = p_message AND m.receipt = p_receipt
      AND m.dead_at IS NULL;
  RETURN FOUND;
END $$;

-- Returns held messages the consumer never handled (behind a failed one in its batch): visible at
-- once, and their receive is not counted (security review M4), in one call (L6).
CREATE FUNCTION return_event_messages(p_queue text, p_messages uuid[], p_receipts uuid[])
RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_count integer;
BEGIN
  IF coalesce(cardinality(p_messages), 0) > 100
     OR coalesce(cardinality(p_messages), 0) <> coalesce(cardinality(p_receipts), 0) THEN
    RAISE EXCEPTION 'psc:event_queue_batch';
  END IF;
  UPDATE event_message m SET visible_at = now(), receipt = NULL,
      receive_count = greatest(m.receive_count - 1, 0)
    FROM unnest(coalesce(p_messages, '{}'), coalesce(p_receipts, '{}')) AS s(id, receipt)
    WHERE m.queue = p_queue AND m.message_id = s.id AND m.receipt = s.receipt AND m.dead_at IS NULL;
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

-- Dead-letters a held message the consumer refused before handling it (an envelope that does not
-- match its row); audited in the row's tenant, with identifiers only.
CREATE FUNCTION dead_letter_event_message(p_queue text, p_message uuid, p_receipt uuid,
  p_reason text)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
BEGIN
  IF p_reason IS DISTINCT FROM 'invalid_envelope' THEN
    RAISE EXCEPTION 'psc:event_queue_reason';
  END IF;
  UPDATE event_message m SET dead_at = now(), dead_reason = p_reason, receipt = NULL
    WHERE m.queue = p_queue AND m.message_id = p_message AND m.receipt = p_receipt
      AND m.dead_at IS NULL
    RETURNING m.tenant_id, m.event_type, m.receive_count INTO r;
  IF NOT FOUND THEN
    RETURN false;
  END IF;
  INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
    VALUES (r.tenant_id, NULL, 'eventDeadLettered', 'failure', 'domain_event', p_message::text,
      jsonb_build_object('queue', p_queue, 'eventType', r.event_type, 'reason', p_reason,
        'receives', r.receive_count, 'raisedBy', 'system'));
  RETURN true;
END $$;

-- ---------- Retention (DATA_MODEL R-OPS: 90 days) ----------
-- Relayed outbox rows, ledger rows and dead messages older than 90 days, at most p_batch of each.
CREATE FUNCTION purge_event_tables(p_batch integer)
RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_batch integer := least(greatest(p_batch, 1), 10000);
  v_total integer := 0;
  v_count integer;
BEGIN
  DELETE FROM outbox_event o WHERE o.id IN (
    SELECT o2.id FROM outbox_event o2
    WHERE o2.relayed_at IS NOT NULL AND o2.relayed_at < now() - interval '90 days'
    ORDER BY o2.relayed_at LIMIT v_batch);
  GET DIAGNOSTICS v_count = ROW_COUNT;
  v_total := v_total + v_count;
  DELETE FROM consumed_event c WHERE (c.consumer, c.tenant_id, c.event_id) IN (
    SELECT c2.consumer, c2.tenant_id, c2.event_id FROM consumed_event c2
    WHERE c2.consumed_at < now() - interval '90 days'
    ORDER BY c2.consumed_at LIMIT v_batch);
  GET DIAGNOSTICS v_count = ROW_COUNT;
  v_total := v_total + v_count;
  DELETE FROM event_message m WHERE (m.queue, m.message_id) IN (
    SELECT m2.queue, m2.message_id FROM event_message m2
    WHERE m2.dead_at IS NOT NULL AND m2.dead_at < now() - interval '90 days'
    ORDER BY m2.dead_at LIMIT v_batch);
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_total + v_count;
END $$;

REVOKE ALL ON FUNCTION relay_outbox_claim(integer, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION enqueue_event_messages(text, uuid[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION relay_outbox_mark(uuid[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION receive_event_messages(text, integer, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION event_message_tenant(text, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION delete_event_message(text, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION release_event_message(text, uuid, uuid, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION dead_letter_event_message(text, uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION purge_event_tables(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION record_consumed_event(text, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION return_event_messages(text, uuid[], uuid[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION relay_outbox_claim(integer, integer) TO psc_app;
GRANT EXECUTE ON FUNCTION enqueue_event_messages(text, uuid[]) TO psc_app;
GRANT EXECUTE ON FUNCTION relay_outbox_mark(uuid[]) TO psc_app;
GRANT EXECUTE ON FUNCTION receive_event_messages(text, integer, integer) TO psc_app;
GRANT EXECUTE ON FUNCTION event_message_tenant(text, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION delete_event_message(text, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION release_event_message(text, uuid, uuid, integer) TO psc_app;
GRANT EXECUTE ON FUNCTION dead_letter_event_message(text, uuid, uuid, text) TO psc_app;
GRANT EXECUTE ON FUNCTION purge_event_tables(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION record_consumed_event(text, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION return_event_messages(text, uuid[], uuid[]) TO psc_app;
