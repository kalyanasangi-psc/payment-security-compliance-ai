-- Follow-up to 1.5d (V16): the cancel Core owes the AI service for a run it expired is kept durably until
-- the AI service confirms it (1.5d security re-review, info: cancels skipped by a sweep were lost for
-- good, so under a slow AI service an orphaned graph kept spending gateway and LLM budget until its
-- own limits stopped it). Additive only: no existing row changes meaning, and agent_run is untouched
-- (a failed run stays immutable, V13), which is why the marker is a table and not a column.
--
-- Write path enforced here, independently of the Java code:
--   * expire_agent_runs (V15, replaced below with the same body plus one insert) records a pending
--     cancel for every run it fails, in the same transaction. The row is born claimed by that sweep
--     (attempts = 1, leased for 2 minutes), so the sweep that ended the run sends its cancel first.
--   * claim_agent_run_cancels hands out due pending cancels (identifiers only), bounded and SKIP
--     LOCKED, and leases each one with an exponential backoff (2, 4, 8, then 16 minutes). The lease is
--     far longer than one sweep's cancel budget plus one request timeout (10 s + 10 s), so another
--     Core replica cannot claim a row while its cancel is in flight. It gives up on a row after 8
--     attempts or 6 hours (only once the last lease has run out), and audits that in the run's tenant
--     as agentRunCancelAbandoned.
--   * settle_agent_run_cancels deletes the cancels the AI service confirmed and returns the ones a
--     sweep claimed but did not send (budget spent, or an earlier cancel unconfirmed), without
--     counting them as attempts. It is fenced by the claim number (attempts) the sweep was handed:
--     a settle that arrives after its lease ran out and another sweep re-claimed the row changes
--     nothing (security review L1). attempts counts claims, not confirmed sends: a claim lost to a
--     stopped Core or a failed settle still counts.
--   * The queued thread is bound to its run by a foreign key on (tenant, run, thread), so a queued
--     cancel can only ever stop the graph of the run it was recorded for (security review I2).
--   * psc_app has no privilege on the table: it may only call the three functions. The table is
--     under FORCE RLS like every tenant table; the owner policies below reach only this table.
--
-- Rollback (forward-only like V13-V15; a later migration would): restore the V15 body of
-- expire_agent_runs (CREATE OR REPLACE without the insert), DROP FUNCTION claim_agent_run_cancels and
-- settle_agent_run_cancels, DROP TABLE agent_run_pending_cancel, ALTER TABLE agent_run DROP CONSTRAINT
-- agent_run_tenant_id_thread. Only cancels not yet confirmed are
-- lost (the 1.5d behaviour); no run, audit or tenant data changes.

-- Additive: thread_id is already unique, so this key only names the (tenant, run, thread) triple.
ALTER TABLE agent_run ADD CONSTRAINT agent_run_tenant_id_thread UNIQUE (tenant_id, id, thread_id);

CREATE TABLE agent_run_pending_cancel (
  run_id           uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  thread_id        uuid NOT NULL,
  created_at       timestamptz NOT NULL DEFAULT now(),
  attempts         integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 20),
  next_attempt_at  timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id, run_id, thread_id) REFERENCES agent_run (tenant_id, id, thread_id)
);
CREATE INDEX agent_run_pending_cancel_due ON agent_run_pending_cancel (next_attempt_at);

ALTER TABLE agent_run_pending_cancel ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_run_pending_cancel FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON agent_run_pending_cancel
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
-- FORCE RLS binds the definers (owner) too. The table holds identifiers only and is written by the
-- three functions of this migration alone (SchemaGuardTest keeps the set of definers explicit).
CREATE POLICY owner_pending_cancels ON agent_run_pending_cancel TO psc_owner
  USING (true) WITH CHECK (attempts BETWEEN 0 AND 8);

CREATE OR REPLACE FUNCTION expire_agent_runs(p_batch integer)
RETURNS TABLE (run_id uuid, thread_id uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
BEGIN
  FOR r IN
    -- SKIP LOCKED: concurrent sweeps (several Core replicas) and in-flight customer requests that
    -- hold the row never block each other, and each run is failed by exactly one transaction.
    SELECT a.id, a.tenant_id, a.thread_id, a.segment_no, a.segment_ends_at
    FROM agent_run a
    WHERE a.status = 'running' AND a.segment_ends_at < now()
    ORDER BY a.segment_ends_at
    LIMIT least(greatest(p_batch, 1), 1000)
    FOR UPDATE SKIP LOCKED
  LOOP
    UPDATE agent_run a SET status = 'failed', ended_at = now(), row_version = a.row_version + 1
      WHERE a.id = r.id AND a.tenant_id = r.tenant_id AND a.status = 'running';
    IF NOT FOUND THEN
      CONTINUE;
    END IF;
    -- Audited in the run's tenant; salt, txid and occurred_at are stamped by the V6 trigger.
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'agentRunExpired', 'success', 'agent_run', r.id::text,
        jsonb_build_object('reason', 'segment_deadline', 'threadId', r.thread_id::text,
          'segmentNo', r.segment_no,
          'segmentEndsAt', to_char(r.segment_ends_at AT TIME ZONE 'UTC',
            'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'runFailed', 'true', 'raisedBy', 'system'));
    -- The cancel this run is owed, claimed by this sweep (V16): kept until the AI service confirms it.
    INSERT INTO agent_run_pending_cancel (run_id, tenant_id, thread_id, attempts, next_attempt_at)
      VALUES (r.id, r.tenant_id, r.thread_id, 1, now() + interval '2 minutes');
    run_id := r.id;
    thread_id := r.thread_id;
    RETURN NEXT;
  END LOOP;
END $$;

CREATE FUNCTION claim_agent_run_cancels(p_batch integer)
RETURNS TABLE (run_id uuid, thread_id uuid, claim integer)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
BEGIN
  -- Give up on cancels the AI service never confirmed: after 8 attempts or 6 hours, and only once the
  -- last attempt's lease has run out (it may still be in flight before that).
  FOR r IN
    SELECT p.run_id, p.tenant_id, p.thread_id, p.attempts, p.created_at
    FROM agent_run_pending_cancel p
    WHERE p.next_attempt_at <= now()
      AND (p.attempts >= 8 OR p.created_at < now() - interval '6 hours')
    ORDER BY p.next_attempt_at
    LIMIT least(greatest(p_batch, 1), 1000)
    FOR UPDATE SKIP LOCKED
  LOOP
    DELETE FROM agent_run_pending_cancel p WHERE p.run_id = r.run_id;
    -- Audited in the run's tenant, like the expiry itself.
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'agentRunCancelAbandoned', 'failure', 'agent_run', r.run_id::text,
        jsonb_build_object('reason', 'cancel_unconfirmed', 'threadId', r.thread_id::text,
          'claims', r.attempts,
          'pendingSince', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'raisedBy', 'system'));
  END LOOP;

  -- Claim due cancels, oldest first; the backoff is also the lease that keeps other sweeps away.
  RETURN QUERY
    WITH due AS (
      SELECT p.run_id FROM agent_run_pending_cancel p
      WHERE p.next_attempt_at <= now() AND p.attempts < 8
        AND p.created_at >= now() - interval '6 hours'
      ORDER BY p.next_attempt_at
      LIMIT least(greatest(p_batch, 1), 1000)
      FOR UPDATE SKIP LOCKED),
    claimed AS (
      UPDATE agent_run_pending_cancel p SET attempts = p.attempts + 1,
        next_attempt_at = now() + interval '1 minute' * power(2, least(p.attempts + 1, 4))
      FROM due WHERE p.run_id = due.run_id
      RETURNING p.run_id, p.thread_id, p.attempts, p.created_at)
    SELECT c.run_id, c.thread_id, c.attempts FROM claimed c ORDER BY c.created_at;
END $$;

-- Each cancel is given as (run, claim): the claim number the caller was handed (1 for a run
-- expire_agent_runs returned). A row re-claimed since then no longer matches and is left alone.
CREATE FUNCTION settle_agent_run_cancels(p_confirmed uuid[], p_confirmed_claims integer[],
  p_unsent uuid[], p_unsent_claims integer[])
RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF coalesce(cardinality(p_confirmed), 0) > 2000 OR coalesce(cardinality(p_unsent), 0) > 2000
     OR coalesce(cardinality(p_confirmed), 0) <> coalesce(cardinality(p_confirmed_claims), 0)
     OR coalesce(cardinality(p_unsent), 0) <> coalesce(cardinality(p_unsent_claims), 0) THEN
    RAISE EXCEPTION 'psc:agent_run_cancel_batch';
  END IF;
  DELETE FROM agent_run_pending_cancel p
    USING unnest(coalesce(p_confirmed, '{}'), coalesce(p_confirmed_claims, '{}')) AS s(id, claim)
    WHERE p.run_id = s.id AND p.attempts = s.claim;
  -- Claimed by the caller (still leased) but never sent: due again, and the attempt does not count.
  UPDATE agent_run_pending_cancel p SET attempts = greatest(p.attempts - 1, 0), next_attempt_at = now()
    FROM unnest(coalesce(p_unsent, '{}'), coalesce(p_unsent_claims, '{}')) AS s(id, claim)
    WHERE p.run_id = s.id AND p.attempts = s.claim AND p.next_attempt_at > now();
END $$;

-- Restated after the replace (it keeps owner and ACL; this costs nothing, security review I5).
REVOKE ALL ON FUNCTION expire_agent_runs(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION expire_agent_runs(integer) TO psc_app;
REVOKE ALL ON FUNCTION claim_agent_run_cancels(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION settle_agent_run_cancels(uuid[], integer[], uuid[], integer[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION claim_agent_run_cancels(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION settle_agent_run_cancels(uuid[], integer[], uuid[], integer[]) TO psc_app;
