-- Increment 1.6a (V13): agent runs, tool calls and verification results (ADR-0003 rev 3, ADR-0018 revs 3-4,
-- INTERNAL_TOOL_CONTRACTS.md, LLD section 5). All tables are tenant data under FORCE RLS; psc_app is
-- the only grantee. Additive only: no existing row changes meaning.
--
-- Write paths enforced here, independently of the Java code:
--   * A run starts as 'running' on an open assessment version, in the assessment's own product, with
--     no calls counted. Its identity (assessment, version, product, thread, graph, initiator) never
--     changes. Status moves only running -> interrupted | completed | cancelled | failed and
--     interrupted -> running (resume: a new segment) | cancelled | failed; terminal runs never change.
--     The tool-call counter only grows and is capped at 500 (LLD 5.1).
--   * Tool-call records are append-only. A successful call's idempotency key is unique per
--     (tenant, run, tool, key); only successful state-changing calls keep a response, and it holds ids
--     and verdicts only (never read results, evidence or tokens).
--   * Verification results are append-only, one per verification run, for an enumerated requirement
--     of an open version.

-- ---------- Runs ----------
CREATE TABLE agent_run (
  id                      uuid PRIMARY KEY,
  tenant_id               uuid NOT NULL REFERENCES tenant (id),
  assessment_id           uuid NOT NULL,
  version_id              uuid NOT NULL,
  product_id              uuid NOT NULL,
  thread_id               uuid NOT NULL UNIQUE,
  graph                   text NOT NULL CHECK (graph IN ('discovery', 'scoping_applicability',
    'planning_collection', 'validation_gaps', 'verification', 'reporting')),
  graph_version           text NOT NULL CHECK (graph_version ~ '^[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}$'),
  scope_table_version     text NOT NULL CHECK (scope_table_version ~ '^[0-9]{1,4}$'),
  -- The conclusion a verification run is bound to (SR-10); only verification runs have one.
  subject_requirement_id  text,
  initiated_by            uuid NOT NULL REFERENCES app_user (id),
  membership_id           uuid NOT NULL,
  status                  text NOT NULL CHECK (status IN ('running', 'interrupted', 'completed',
    'cancelled', 'failed')),
  tool_calls              integer NOT NULL DEFAULT 0 CHECK (tool_calls BETWEEN 0 AND 500),
  segment_no              integer NOT NULL DEFAULT 1 CHECK (segment_no >= 1),
  segment_started_at      timestamptz NOT NULL DEFAULT now(),
  segment_ends_at         timestamptz NOT NULL,
  created_at              timestamptz NOT NULL DEFAULT now(),
  ended_at                timestamptz,
  row_version             bigint NOT NULL DEFAULT 1,
  CHECK (coalesce((ended_at IS NULL) = (status IN ('running', 'interrupted')), false)),
  CHECK (coalesce((graph = 'verification') = (subject_requirement_id IS NOT NULL), false)),
  CHECK (coalesce(segment_ends_at > segment_started_at
    AND segment_ends_at <= segment_started_at + interval '30 minutes', false)),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id)
    REFERENCES assessment_version (tenant_id, assessment_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id),
  FOREIGN KEY (tenant_id, membership_id) REFERENCES membership (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id, subject_requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
-- At most one active run per version, graph and subject.
CREATE UNIQUE INDEX agent_run_one_active ON agent_run
  (tenant_id, version_id, graph, coalesce(subject_requirement_id, ''))
  WHERE status IN ('running', 'interrupted');
CREATE INDEX agent_run_assessment ON agent_run (tenant_id, assessment_id, created_at);

-- ---------- Tool calls ----------
CREATE TABLE agent_tool_call (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  run_id           uuid NOT NULL,
  segment_no       integer NOT NULL CHECK (segment_no >= 1),
  tool             text NOT NULL CHECK (tool ~ '^[a-z][a-z0-9_]{0,63}$'),
  idempotency_key  uuid,
  request_sha256   text NOT NULL CHECK (request_sha256 ~ '^[a-f0-9]{64}$'),
  outcome          text NOT NULL CHECK (outcome IN ('success', 'rejected')),
  http_status      integer NOT NULL CHECK (http_status BETWEEN 200 AND 599),
  error_code       text CHECK (error_code ~ '^[A-Z][A-Z0-9_]{0,63}$'),
  -- Requirement id or scope decision id the call concerned (identifiers only, for G15 lineage).
  subject_ref      text CHECK (length(subject_ref) BETWEEN 1 AND 128),
  response_body    jsonb,
  response_bytes   integer NOT NULL DEFAULT 0 CHECK (response_bytes BETWEEN 0 AND 65536),
  token_jti        text NOT NULL CHECK (token_jti ~ '^[A-Za-z0-9-]{1,64}$'),
  created_at       timestamptz NOT NULL DEFAULT now(),
  CHECK (coalesce((outcome = 'success') = (error_code IS NULL), false)),
  CHECK (coalesce(outcome = 'success' OR response_body IS NULL, false)),
  -- A successful call keeps its key; a re-run read replay (no stored response) is counted without
  -- one so the unique key stays on the first call (security review 1.6a L4).
  CHECK (coalesce(outcome = 'rejected' OR idempotency_key IS NOT NULL OR response_body IS NULL,
    false)),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id)
);
CREATE UNIQUE INDEX agent_tool_call_idempotency ON agent_tool_call
  (tenant_id, run_id, tool, idempotency_key) WHERE outcome = 'success';
CREATE INDEX agent_tool_call_run ON agent_tool_call (tenant_id, run_id, tool, outcome);
CREATE INDEX agent_tool_call_subject ON agent_tool_call (tenant_id, subject_ref)
  WHERE outcome = 'success' AND subject_ref IS NOT NULL;

-- ---------- Verification results (verification graph output, SR-10) ----------
CREATE TABLE verification_result (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  version_id      uuid NOT NULL,
  requirement_id  text NOT NULL,
  run_id          uuid NOT NULL,
  outcome         text NOT NULL CHECK (outcome IN ('agree', 'disagree', 'insufficient')),
  -- AI-written, DLP- and vocabulary-checked; shown to reviewers as untrusted text.
  reasons         text NOT NULL CHECK (length(reasons) BETWEEN 1 AND 4000),
  proposed_by     uuid NOT NULL REFERENCES app_user (id),
  review_id       uuid,
  created_at      timestamptz NOT NULL DEFAULT now(),
  CHECK (coalesce((outcome = 'agree') = (review_id IS NULL), false)),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, run_id),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id)
);
CREATE INDEX verification_result_requirement ON verification_result
  (tenant_id, version_id, requirement_id, created_at DESC);

-- ---------- AI-proposed scope decisions keep their source and run ----------
ALTER TABLE scope_decision
  ADD COLUMN source text NOT NULL DEFAULT 'human' CHECK (source IN ('human', 'ai')),
  ADD COLUMN agent_run_id uuid,
  -- Citations of an AI proposal (lineage, security review 1.6a L5): [{kind, ref}], ids only.
  ADD COLUMN citations jsonb NOT NULL DEFAULT '[]'
    CHECK (jsonb_typeof(citations) = 'array' AND jsonb_array_length(citations) <= 20),
  ADD CONSTRAINT scope_decision_ai_run CHECK (coalesce((source = 'ai') = (agent_run_id IS NOT NULL), false)),
  ADD CONSTRAINT scope_decision_agent_run FOREIGN KEY (tenant_id, agent_run_id)
    REFERENCES agent_run (tenant_id, id);

-- ---------- Review kind for AI escalations (request_human_review, verification disagreement) ----
ALTER TABLE review_task DROP CONSTRAINT review_task_kind_check;
ALTER TABLE review_task ADD CONSTRAINT review_task_kind_check CHECK (kind IN ('profile_confirmation',
  'scope_approval', 'not_applicable_approval', 'finding_acceptance', 'verification_escalation',
  'test_plan_approval', 'remediation_closure', 'report_approval', 'migration_approval',
  'pack_advisory_review', 'ai_review_request'));

-- ---------- RLS ----------
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['agent_run', 'agent_tool_call', 'verification_result'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;

-- ---------- Triggers ----------
-- A run starts running, uncounted, in the assessment's own product.
CREATE FUNCTION check_agent_run_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.status <> 'running' OR NEW.tool_calls <> 0 OR NEW.segment_no <> 1 OR NEW.ended_at IS NOT NULL THEN
    RAISE EXCEPTION 'psc:agent_run_state';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM assessment a WHERE a.tenant_id = NEW.tenant_id
      AND a.id = NEW.assessment_id AND a.product_id = NEW.product_id) THEN
    RAISE EXCEPTION 'psc:agent_run_product';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_insert BEFORE INSERT ON agent_run
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_insert();
CREATE TRIGGER agent_run_closed_version BEFORE INSERT ON agent_run
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();

CREATE FUNCTION check_agent_run_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.assessment_id <> OLD.assessment_id
     OR NEW.version_id <> OLD.version_id OR NEW.product_id <> OLD.product_id
     OR NEW.thread_id <> OLD.thread_id OR NEW.graph <> OLD.graph
     OR NEW.graph_version <> OLD.graph_version OR NEW.scope_table_version <> OLD.scope_table_version
     OR NEW.subject_requirement_id IS DISTINCT FROM OLD.subject_requirement_id
     OR NEW.initiated_by <> OLD.initiated_by OR NEW.membership_id <> OLD.membership_id
     OR NEW.created_at <> OLD.created_at THEN
    RAISE EXCEPTION 'psc:agent_run_identity_immutable';
  END IF;
  IF OLD.status IN ('completed', 'cancelled', 'failed') THEN
    RAISE EXCEPTION 'psc:agent_run_ended';
  END IF;
  IF NEW.status <> OLD.status AND NOT (
       (OLD.status = 'running' AND NEW.status IN ('interrupted', 'completed', 'cancelled', 'failed'))
    OR (OLD.status = 'interrupted' AND NEW.status IN ('running', 'cancelled', 'failed'))) THEN
    RAISE EXCEPTION 'psc:agent_run_state';
  END IF;
  IF NEW.tool_calls < OLD.tool_calls THEN
    RAISE EXCEPTION 'psc:agent_run_counter';
  END IF;
  -- A new segment only on resume, numbered consecutively; otherwise the segment never moves.
  IF OLD.status = 'interrupted' AND NEW.status = 'running' THEN
    IF NEW.segment_no <> OLD.segment_no + 1 OR NEW.segment_started_at <= OLD.segment_started_at THEN
      RAISE EXCEPTION 'psc:agent_run_segment';
    END IF;
  ELSIF NEW.segment_no <> OLD.segment_no OR NEW.segment_started_at <> OLD.segment_started_at
     OR NEW.segment_ends_at <> OLD.segment_ends_at THEN
    RAISE EXCEPTION 'psc:agent_run_segment';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_change BEFORE UPDATE ON agent_run
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_change();
CREATE TRIGGER agent_run_no_delete BEFORE DELETE ON agent_run
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE TRIGGER agent_tool_call_append_only BEFORE UPDATE OR DELETE ON agent_tool_call
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE TRIGGER verification_result_append_only BEFORE UPDATE OR DELETE ON verification_result
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER verification_result_closed_version BEFORE INSERT ON verification_result
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();

-- ---------- Grants ----------
GRANT SELECT, INSERT ON agent_run, agent_tool_call, verification_result TO psc_app;
GRANT UPDATE (status, tool_calls, segment_no, segment_started_at, segment_ends_at, ended_at,
  row_version) ON agent_run TO psc_app;
