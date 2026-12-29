-- Milestone M5, part 2: metering and limits per company (FR-COM-01, FR-TEN-04, NFR-SCL-04, ADR-0026 amendment 1).
-- Only adds, so the earlier program runs with it. It is applied while no other program writes for a moment: what
-- was used before is carried over once.
--
-- Enforced here, independently of the Java code:
--   * What was used is recorded by triggers, once per call, file or assessment, and never changes.
--   * A company sees only its own records and counters.
--   * Requests are counted in one statement, so two at the same moment count as two.
--
-- Rollback (forward-only; a later migration would): drop the triggers, functions and the two tables, and
-- narrow the two lists of notification.

CREATE TABLE usage_record (
  id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id    uuid NOT NULL REFERENCES tenant (id),
  metric       text NOT NULL CHECK (metric IN ('ai_cost_micros', 'ai_tokens', 'evidence_bytes', 'assessments')),
  quantity     bigint NOT NULL CHECK (quantity >= 0),
  -- The AI call, evidence version or assessment.
  subject_id   uuid NOT NULL,
  occurred_at  timestamptz NOT NULL,
  UNIQUE (tenant_id, metric, subject_id)
);
CREATE INDEX usage_record_period ON usage_record (tenant_id, occurred_at);
ALTER TABLE usage_record ENABLE ROW LEVEL SECURITY;
ALTER TABLE usage_record FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON usage_record
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT ON usage_record TO psc_app;
GRANT INSERT (tenant_id, metric, quantity, subject_id, occurred_at) ON usage_record TO psc_app;

-- One row per limit, and per person for requests. Its lock makes "is there room?" and "take it" one step. What is
-- in use is counted from the records themselves, so nothing stays taken after a crash.
CREATE TABLE quota_counter (
  id            uuid NOT NULL DEFAULT gen_random_uuid(),
  tenant_id     uuid NOT NULL REFERENCES tenant (id),
  key           text NOT NULL CHECK (key ~ '^[a-z_]{1,40}(:[0-9a-f-]{36})?$'),
  window_start  timestamptz NOT NULL DEFAULT date_trunc('minute', now()),
  used          bigint NOT NULL DEFAULT 0 CHECK (used >= 0),
  -- The level administrators were last told about, in percent.
  level         smallint NOT NULL DEFAULT 0 CHECK (level IN (0, 80, 100)),
  PRIMARY KEY (tenant_id, key),
  UNIQUE (tenant_id, id)
);
ALTER TABLE quota_counter ENABLE ROW LEVEL SECURITY;
ALTER TABLE quota_counter FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON quota_counter
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT ON quota_counter TO psc_app;
GRANT INSERT (tenant_id, key, window_start, used) ON quota_counter TO psc_app;
GRANT UPDATE (window_start, used, level) ON quota_counter TO psc_app;

-- ---------- Reports of model calls after a run ended ----------
-- A call that was under way when its run was cancelled or failed cost money too: it may still be reported for
-- five minutes. Suggestions are written only while the run is running, as before (V30).
CREATE FUNCTION check_ai_call_insert() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id
      AND r.version_id = NEW.version_id
      AND (r.status = 'running' OR coalesce(r.ended_at, r.segment_ends_at) > now() - interval '5 minutes')) THEN
    RAISE EXCEPTION 'psc:ai_record_run';
  END IF;
  RETURN NEW;
END $$;
DROP TRIGGER ai_call_insert ON ai_call;
CREATE TRIGGER ai_call_insert BEFORE INSERT ON ai_call
  FOR EACH ROW EXECUTE FUNCTION check_ai_call_insert();

-- ---------- Recording ----------
CREATE FUNCTION record_ai_usage() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  INSERT INTO usage_record (tenant_id, metric, quantity, subject_id, occurred_at) VALUES
    (NEW.tenant_id, 'ai_cost_micros', NEW.cost_micros, NEW.id, NEW.created_at),
    (NEW.tenant_id, 'ai_tokens', NEW.tokens_in::bigint + NEW.tokens_out, NEW.id, NEW.created_at);
  RETURN NULL;
END $$;
CREATE TRIGGER ai_call_usage AFTER INSERT ON ai_call FOR EACH ROW EXECUTE FUNCTION record_ai_usage();

CREATE FUNCTION record_evidence_usage() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  INSERT INTO usage_record (tenant_id, metric, quantity, subject_id, occurred_at)
    SELECT NEW.tenant_id, 'evidence_bytes', coalesce(u.received_size_bytes, u.size_bytes), NEW.id, NEW.created_at
    FROM evidence_upload u WHERE u.tenant_id = NEW.tenant_id AND u.id = NEW.upload_id;
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_version_usage AFTER INSERT ON evidence_version
  FOR EACH ROW EXECUTE FUNCTION record_evidence_usage();

CREATE FUNCTION record_assessment_usage() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  INSERT INTO usage_record (tenant_id, metric, quantity, subject_id, occurred_at)
    VALUES (NEW.tenant_id, 'assessments', 1, NEW.id, NEW.created_at);
  RETURN NULL;
END $$;
CREATE TRIGGER assessment_usage AFTER INSERT ON assessment FOR EACH ROW EXECUTE FUNCTION record_assessment_usage();

-- ---------- What was used before ----------
-- The owner reads these tables only inside this transaction; row level security is forced again below.
ALTER TABLE ai_call NO FORCE ROW LEVEL SECURITY;
ALTER TABLE evidence_version NO FORCE ROW LEVEL SECURITY;
ALTER TABLE evidence_upload NO FORCE ROW LEVEL SECURITY;
ALTER TABLE assessment NO FORCE ROW LEVEL SECURITY;
ALTER TABLE usage_record NO FORCE ROW LEVEL SECURITY;
INSERT INTO usage_record (tenant_id, metric, quantity, subject_id, occurred_at)
  SELECT tenant_id, 'ai_cost_micros', cost_micros, id, created_at FROM ai_call
  UNION ALL
  SELECT tenant_id, 'ai_tokens', tokens_in::bigint + tokens_out, id, created_at FROM ai_call
  UNION ALL
  SELECT v.tenant_id, 'evidence_bytes', coalesce(u.received_size_bytes, u.size_bytes), v.id, v.created_at
    FROM evidence_version v JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
  UNION ALL
  SELECT tenant_id, 'assessments', 1, id, created_at FROM assessment;
ALTER TABLE ai_call FORCE ROW LEVEL SECURITY;
ALTER TABLE evidence_version FORCE ROW LEVEL SECURITY;
ALTER TABLE evidence_upload FORCE ROW LEVEL SECURITY;
ALTER TABLE assessment FORCE ROW LEVEL SECURITY;
ALTER TABLE usage_record FORCE ROW LEVEL SECURITY;

-- ---------- Notices about limits ----------
ALTER TABLE notification DROP CONSTRAINT notification_kind_check,
  ADD CONSTRAINT notification_kind_check CHECK (kind IN ('review_waiting', 'review_decided', 'evidence_requested',
    'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon', 'overdue',
    'key_suspended', 'recovery_requested', 'limit_near', 'limit_reached')),
  DROP CONSTRAINT notification_subject_kind_check,
  ADD CONSTRAINT notification_subject_kind_check CHECK (subject_kind IN ('review_task', 'evidence_request',
    'evidence_upload', 'remediation', 'agent_run', 'webauthn_credential', 'recovery_request', 'quota'));
ALTER TABLE notification_preference DROP CONSTRAINT notification_preference_kind_check,
  ADD CONSTRAINT notification_preference_kind_check CHECK (kind IN ('review_waiting', 'review_decided',
    'evidence_requested', 'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon',
    'overdue', 'limit_near', 'limit_reached'));

REVOKE ALL ON FUNCTION record_ai_usage() FROM PUBLIC;
REVOKE ALL ON FUNCTION record_evidence_usage() FROM PUBLIC;
REVOKE ALL ON FUNCTION record_assessment_usage() FROM PUBLIC;
