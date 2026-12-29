-- Milestone M5, part 1: notifications (FR-NOT-01, FR-NOT-03), the first consumers of Core's domain events (ADR-0002).
-- Adds tables, functions and two triggers that announce events, and one column to what
-- my_guest_invitations returns; no existing row or column changes, so the
-- earlier program runs with it (it ignores the new events: nothing subscribes to them there).
--
-- Enforced here, independently of the Java code:
--   * A person reads and marks only notices addressed to them in the tenant they work in. The consumer that
--     writes notices has no user, so it cannot read any.
--   * A notice names its subject by kind, id and requirement number only; there is no column for text.
--   * An email goes to a verified address of an active member, or to the address of an open invitation, both
--     read when it is sent (claim_notification_emails). The claim returns the address and the company's
--     name, nothing else about the subject.
--   * A due date is announced once per stage (raise_due_reminders).
--
-- Rollback (forward-only; a later migration would): drop the triggers, new functions, the two owner policies and
-- the four tables. Nothing else refers to them.

-- ---------- Notices ----------
CREATE TABLE notification (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  user_id         uuid NOT NULL REFERENCES app_user (id),
  kind            text NOT NULL CHECK (kind IN ('review_waiting', 'review_decided', 'evidence_requested',
                    'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon',
                    'overdue', 'key_suspended', 'recovery_requested')),
  subject_kind    text NOT NULL CHECK (subject_kind IN ('review_task', 'evidence_request', 'evidence_upload',
                    'remediation', 'agent_run', 'webauthn_credential', 'recovery_request')),
  subject_id      uuid NOT NULL,
  assessment_id   uuid,
  product_id      uuid,
  requirement_id  text CHECK (length(requirement_id) BETWEEN 1 AND 128),
  event_id        uuid NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now(),
  read_at         timestamptz,
  UNIQUE (tenant_id, user_id, kind, subject_id, event_id),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id),
  CHECK ((assessment_id IS NULL) = (product_id IS NULL))
);
CREATE INDEX notification_list ON notification (tenant_id, user_id, created_at DESC, id DESC);
CREATE INDEX notification_age ON notification (created_at);

ALTER TABLE notification ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification FORCE ROW LEVEL SECURITY;
-- Reading and marking need the person. The consumer, which has no user, writes for anybody in the tenant; with
-- a signed-in person nobody else can be told anything.
CREATE POLICY tenant_isolation ON notification
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
         AND user_id = nullif(current_setting('app.user_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
              AND user_id = coalesce(nullif(current_setting('app.user_id', true), '')::uuid, user_id));
CREATE POLICY owner_purge_notifications ON notification FOR DELETE TO psc_owner
  USING (created_at < now() - interval '180 days');
CREATE POLICY owner_read_old_notifications ON notification FOR SELECT TO psc_owner
  USING (created_at < now() - interval '180 days');
GRANT SELECT ON notification TO psc_app;
GRANT INSERT (id, tenant_id, user_id, kind, subject_kind, subject_id, assessment_id, product_id,
  requirement_id, event_id) ON notification TO psc_app;
GRANT UPDATE (read_at) ON notification TO psc_app;

-- ---------- Which emails a person wants ----------
-- A missing row means yes. Security notices are always sent and cannot be named here.
CREATE TABLE notification_preference (
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  user_id     uuid NOT NULL REFERENCES app_user (id),
  kind        text NOT NULL CHECK (kind IN ('review_waiting', 'review_decided', 'evidence_requested',
                'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon',
                'overdue')),
  email       boolean NOT NULL,
  updated_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, user_id, kind)
);
ALTER TABLE notification_preference ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification_preference FORCE ROW LEVEL SECURITY;
-- Without a signed-in person (the consumer) every preference of the tenant is readable; a person sees and
-- changes only their own.
CREATE POLICY tenant_isolation ON notification_preference
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
         AND user_id = coalesce(nullif(current_setting('app.user_id', true), '')::uuid, user_id))
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
              AND user_id = nullif(current_setting('app.user_id', true), '')::uuid);
GRANT SELECT ON notification_preference TO psc_app;
GRANT INSERT (tenant_id, user_id, kind, email) ON notification_preference TO psc_app;
GRANT UPDATE (email, updated_at) ON notification_preference TO psc_app;

-- ---------- Emails to send ----------
CREATE TABLE email_outbox (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  kind             text NOT NULL CHECK (length(kind) BETWEEN 1 AND 64),
  user_id          uuid REFERENCES app_user (id),
  invitation_id    uuid,
  created_at       timestamptz NOT NULL DEFAULT now(),
  -- dropped: the recipient may not receive it any more, or has no verified address.
  status           text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'sent', 'dropped', 'failed')),
  attempts         integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 8),
  next_attempt_at  timestamptz NOT NULL DEFAULT now(),
  settled_at       timestamptz,
  FOREIGN KEY (tenant_id, invitation_id) REFERENCES invitation (tenant_id, id),
  CHECK ((user_id IS NULL) <> (invitation_id IS NULL)),
  CHECK ((kind = 'invitation') = (invitation_id IS NOT NULL)),
  CHECK ((status = 'queued') = (settled_at IS NULL))
);
CREATE INDEX email_outbox_due ON email_outbox (next_attempt_at) WHERE status = 'queued';
CREATE INDEX email_outbox_recent ON email_outbox (tenant_id, user_id, kind, created_at);
ALTER TABLE email_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE email_outbox FORCE ROW LEVEL SECURITY;
-- For the consumer only: who got a security email is nobody's business who is signed in.
CREATE POLICY tenant_isolation ON email_outbox
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
         AND nullif(current_setting('app.user_id', true), '') IS NULL)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
              AND nullif(current_setting('app.user_id', true), '') IS NULL);
CREATE POLICY owner_send_emails ON email_outbox TO psc_owner USING (true) WITH CHECK (true);
GRANT SELECT ON email_outbox TO psc_app;
GRANT INSERT (id, tenant_id, kind, user_id, invitation_id) ON email_outbox TO psc_app;

-- Leases due emails of active tenants for ten minutes each. One that has no recipient any more is dropped and
-- one that failed eight times is given up; neither is returned. Security emails to members go first, then the
-- companies take turns, so that nobody waits for another company's hundreds.
-- A member's address comes from the customer's own sign-in: it is used only if it is an ordinary address in a
-- domain that the platform verified for that sign-in (TM-59).
CREATE FUNCTION claim_notification_emails(p_batch integer)
RETURNS TABLE (email_id uuid, email_kind text, address text, company text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_address text;
  v_company text;
BEGIN
  FOR r IN SELECT e.* FROM email_outbox e
      WHERE e.status = 'queued' AND e.next_attempt_at <= now() AND e.id IN (
        SELECT q.id FROM (SELECT o.id, o.next_attempt_at, o.kind IN ('key_suspended', 'recovery_requested') AS urgent,
              row_number() OVER (PARTITION BY o.tenant_id, o.kind IN ('key_suspended', 'recovery_requested')
                                 ORDER BY o.next_attempt_at, o.id) AS turn
            FROM email_outbox o WHERE o.status = 'queued' AND o.next_attempt_at <= now()) q
          ORDER BY q.urgent DESC, q.turn, q.next_attempt_at LIMIT least(greatest(p_batch, 1), 200))
      FOR UPDATE SKIP LOCKED LOOP
    SELECT t.name INTO v_company FROM tenant t WHERE t.id = r.tenant_id AND t.status = 'active';
    v_address := NULL;
    IF v_company IS NOT NULL AND r.invitation_id IS NOT NULL THEN
      SELECT i.email INTO v_address FROM invitation i WHERE i.tenant_id = r.tenant_id AND i.id = r.invitation_id
        AND i.accepted_at IS NULL AND i.cancelled_at IS NULL AND i.expires_at > now()
        AND i.email ~ '^[!-?A-~]+@[!-?A-~]+$'
        -- A guest could not use it once the administrator who approved it is gone (V10).
        AND (NOT i.guest OR EXISTS (SELECT 1 FROM membership a WHERE a.tenant_id = i.tenant_id
          AND a.user_id = i.approved_by AND 'org_admin' = ANY(a.roles) AND a.scope = '{"type":"tenant"}'::jsonb
          AND (a.valid_to IS NULL OR a.valid_to > now())));
    ELSIF v_company IS NOT NULL THEN
      SELECT u.email INTO v_address FROM app_user u JOIN membership m ON m.user_id = u.id
          JOIN identity_provider p ON p.id = u.identity_provider_id
        WHERE u.id = r.user_id AND u.email_verified_at IS NOT NULL AND m.tenant_id = r.tenant_id
          AND (m.valid_to IS NULL OR m.valid_to > now()) AND u.email ~ '^[!-?A-~]+@[!-?A-~]+$'
          AND lower(split_part(u.email, '@', 2)) = ANY(p.verified_domains);
    END IF;
    IF v_address IS NULL OR r.attempts >= 8 THEN
      UPDATE email_outbox e SET settled_at = now(),
          status = CASE WHEN v_address IS NULL THEN 'dropped' ELSE 'failed' END
        WHERE e.id = r.id;
      CONTINUE;
    END IF;
    UPDATE email_outbox e SET attempts = e.attempts + 1, next_attempt_at = now() + interval '10 minutes'
      WHERE e.id = r.id;
    email_id := r.id;
    email_kind := r.kind;
    address := v_address;
    company := v_company;
    RETURN NEXT;
  END LOOP;
END $$;

-- Records that a claimed email was handed over.
CREATE FUNCTION settle_notification_email(p_id uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  UPDATE email_outbox e SET status = 'sent', settled_at = now()
    WHERE e.id = p_id AND e.status = 'queued' AND e.attempts > 0;
  RETURN FOUND;
END $$;

CREATE FUNCTION purge_notifications(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_batch integer := least(greatest(p_batch, 1), 10000);
  v_notices integer;
  v_emails integer;
BEGIN
  DELETE FROM notification n WHERE n.id IN (SELECT o.id FROM notification o
    WHERE o.created_at < now() - interval '180 days' ORDER BY o.created_at LIMIT v_batch);
  GET DIAGNOSTICS v_notices = ROW_COUNT;
  DELETE FROM email_outbox e WHERE e.id IN (SELECT o.id FROM email_outbox o
    WHERE o.settled_at < now() - interval '30 days' LIMIT v_batch);
  GET DIAGNOSTICS v_emails = ROW_COUNT;
  RETURN v_notices + v_emails;
END $$;

-- ---------- Events written by the database ----------
-- An event as Outbox.append writes it. For state that both Core and definer functions change, so that no
-- way of ending a run or an upload is forgotten. Runs with the caller's rights.
CREATE FUNCTION announce_event(p_tenant uuid, p_type text, p_kind text, p_id uuid, p_related jsonb)
RETURNS void LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE
  v_event uuid := gen_random_uuid();
BEGIN
  INSERT INTO outbox_event (id, tenant_id, event_type, subject_kind, subject_id, envelope)
    VALUES (v_event, p_tenant, p_type, p_kind, p_id::text,
      jsonb_build_object('schemaVersion', '1.0', 'eventId', v_event::text, 'eventType', p_type,
        'tenantId', p_tenant::text,
        'occurredAt', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'source', 'psc-core', 'subject', jsonb_build_object('kind', p_kind, 'id', p_id::text),
        'relatedIds', p_related, 'correlationId', 'none', 'idempotencyKey', v_event::text,
        'orderingKey', p_tenant::text));
END $$;

CREATE FUNCTION announce_agent_run_stop() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM announce_event(NEW.tenant_id, 'agent_run.stopped', 'agent_run', NEW.id,
    jsonb_build_array(NEW.assessment_id::text, NEW.version_id::text));
  RETURN NULL;
END $$;
CREATE TRIGGER agent_run_announce_stop AFTER UPDATE OF status ON agent_run
  FOR EACH ROW WHEN (NEW.status <> OLD.status AND NEW.status IN ('completed', 'failed', 'interrupted'))
  EXECUTE FUNCTION announce_agent_run_stop();

CREATE FUNCTION announce_upload_refused() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM announce_event(NEW.tenant_id, 'evidence.refused', 'evidence_upload', NEW.id,
    jsonb_build_array(NEW.assessment_id::text, NEW.version_id::text));
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_upload_announce_refused AFTER UPDATE OF stage ON evidence_upload
  FOR EACH ROW WHEN (NEW.stage <> OLD.stage AND NEW.stage IN ('rejected', 'failed'))
  EXECUTE FUNCTION announce_upload_refused();

-- ---------- Reminders ----------
-- One row per item, owner, due date and stage that was announced; reviews have no single owner (null uuid).
CREATE TABLE due_reminder (
  tenant_id     uuid NOT NULL REFERENCES tenant (id),
  subject_kind  text NOT NULL CHECK (subject_kind IN ('evidence_request', 'remediation', 'review_task')),
  subject_id    uuid NOT NULL,
  owner_id      uuid NOT NULL,
  due_date      date NOT NULL,
  stage         text NOT NULL CHECK (stage IN ('due_soon', 'overdue')),
  raised_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, subject_kind, subject_id, owner_id, due_date, stage)
);
ALTER TABLE due_reminder ENABLE ROW LEVEL SECURITY;
ALTER TABLE due_reminder FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON due_reminder
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY owner_due_reminders ON due_reminder TO psc_owner USING (true) WITH CHECK (true);
-- Open items only: the owner reads no more of these tables than the reminder needs.
CREATE POLICY owner_read_open_evidence_requests ON evidence_request FOR SELECT TO psc_owner
  USING (status IN ('requested', 'partially_collected'));
CREATE POLICY owner_read_open_remediations ON remediation FOR SELECT TO psc_owner
  USING (status IN ('open', 'in_progress'));

-- Announces, in each item's tenant, what is due within three days or overdue: an event that names the item
-- only. Whoever is told is decided by the consumer. Somebody asked within the last day already knows.
CREATE FUNCTION raise_due_reminders(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_today date := (now() AT TIME ZONE 'UTC')::date;
  v_count integer := 0;
BEGIN
  FOR r IN
    SELECT d.tenant_id, d.kind, d.id, d.owner_id, d.due_date, s.stage
    FROM (SELECT q.tenant_id, 'evidence_request' AS kind, q.id, q.owner_user_id AS owner_id, q.version_id, q.due_date, q.created_at
            FROM evidence_request q WHERE q.status IN ('requested', 'partially_collected')
          UNION ALL
          SELECT m.tenant_id, 'remediation', m.id, m.owner_user_id, m.version_id, m.due_date, m.created_at
            FROM remediation m WHERE m.status IN ('open', 'in_progress')
          UNION ALL
          SELECT k.tenant_id, 'review_task', k.id, '00000000-0000-0000-0000-000000000000'::uuid, k.version_id, (k.due_at AT TIME ZONE 'UTC')::date, k.created_at
            FROM review_task k WHERE k.status IN ('open', 'assigned')) d
      JOIN tenant t ON t.id = d.tenant_id AND t.status = 'active'
      JOIN assessment_version v ON v.tenant_id = d.tenant_id AND v.id = d.version_id AND v.immutable_at IS NULL
      CROSS JOIN LATERAL (SELECT CASE WHEN d.due_date < v_today THEN 'overdue' ELSE 'due_soon' END AS stage) s
    WHERE d.due_date <= v_today + 3
      AND (s.stage = 'overdue' OR d.created_at < now() - interval '1 day')
      AND NOT EXISTS (SELECT 1 FROM due_reminder x WHERE x.tenant_id = d.tenant_id AND x.subject_kind = d.kind
        AND x.subject_id = d.id AND x.owner_id = d.owner_id AND x.due_date = d.due_date AND x.stage = s.stage)
    ORDER BY d.due_date, d.id LIMIT least(greatest(p_batch, 1), 5000)
  LOOP
    INSERT INTO due_reminder (tenant_id, subject_kind, subject_id, owner_id, due_date, stage)
      VALUES (r.tenant_id, r.kind, r.id, r.owner_id, r.due_date, r.stage) ON CONFLICT DO NOTHING;
    IF FOUND THEN
      PERFORM announce_event(r.tenant_id, 'reminder.' || r.stage, r.kind, r.id, '[]'::jsonb);
      v_count := v_count + 1;
    END IF;
  END LOOP;
  RETURN v_count;
END $$;

-- ---------- What an invitation is for ----------
-- As in V3, and to how many products it is limited (null: all), so that nobody accepts without knowing.
DROP FUNCTION my_guest_invitations();
CREATE FUNCTION my_guest_invitations()
RETURNS TABLE (invitation_id uuid, tenant_name text, kind text, roles text[], valid_to timestamptz,
  expires_at timestamptz, product_count integer)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT i.id, t.name, i.kind, i.roles, i.valid_to, i.expires_at,
    CASE WHEN i.scope ->> 'type' = 'products' THEN jsonb_array_length(i.scope -> 'productIds') END
  FROM invitation i JOIN tenant t ON t.id = i.tenant_id
  WHERE i.guest
    AND guest_invitation_usable(i, nullif(current_setting('app.user_id', true), '')::uuid)
  ORDER BY i.created_at
$$;
REVOKE ALL ON FUNCTION my_guest_invitations() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION my_guest_invitations() TO psc_app;

REVOKE ALL ON FUNCTION claim_notification_emails(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION settle_notification_email(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION purge_notifications(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION announce_event(uuid, text, text, uuid, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION raise_due_reminders(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION claim_notification_emails(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION settle_notification_email(uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION purge_notifications(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION announce_event(uuid, text, text, uuid, jsonb) TO psc_app;
GRANT EXECUTE ON FUNCTION raise_due_reminders(integer) TO psc_app;
