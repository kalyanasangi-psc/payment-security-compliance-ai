-- Milestone M4, part 1: what the AI suggests, and what its calls cost (ADR-0018 amendment, ADR-0004 amendment 2).
-- Only adds, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * A suggestion belongs to one tenant, assessment version and running AI run of that version. By itself it
--     changes nothing: no answer, no measure, no status.
--   * Suggested answers and measures wait for a person. Only an open one is decided, once, by the signed-in
--     person; one that was taken over names the record the person created.
--   * Judgements and second opinions are records of what the AI said. They are never decided here: the review
--     of the requirement does that.
--   * What was suggested never changes. A newer suggestion for the same thing replaces the open one.
--   * An AI call keeps counts, versions and its outcome, never a prompt or an answer.
--   * Nothing changes on a closed assessment version (gate 20).

-- Reports of model calls the AI service sent for a run, repeated ones too; they do not use up its tool calls.
ALTER TABLE agent_run ADD COLUMN call_reports integer NOT NULL DEFAULT 0 CHECK (call_reports BETWEEN 0 AND 1000);
GRANT UPDATE (call_reports) ON agent_run TO psc_app;

-- The count starts at 0 and never goes back, as for tool calls (V13).
CREATE FUNCTION check_agent_run_call_reports() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF (TG_OP = 'INSERT' AND NEW.call_reports <> 0) OR (TG_OP = 'UPDATE' AND NEW.call_reports < OLD.call_reports) THEN
    RAISE EXCEPTION 'psc:agent_run_call_reports';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_call_reports BEFORE INSERT OR UPDATE ON agent_run
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_call_reports();

CREATE TABLE ai_suggestion (
  id                   uuid PRIMARY KEY,
  seq                  bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  version_id           uuid NOT NULL,
  run_id               uuid NOT NULL,
  requirement_id       text NOT NULL,
  kind                 text NOT NULL CHECK (kind IN ('answers', 'measure', 'judgement', 'second_opinion')),
  evidence_version_id  uuid,
  definition_id        text CHECK (length(definition_id) BETWEEN 1 AND 128),
  -- AI-written, checked by Core before; shown to people as untrusted plain text.
  content              jsonb NOT NULL CHECK (jsonb_typeof(content) = 'object'
                         AND octet_length(content::text) <= 65536),
  status               text NOT NULL CHECK (status IN ('open', 'taken_over', 'rejected', 'replaced', 'recorded')),
  decided_by           uuid REFERENCES app_user (id),
  decided_at           timestamptz,
  -- The recorded answers or the measure a person created from it.
  result_id            uuid,
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  CHECK ((kind = 'answers') = (evidence_version_id IS NOT NULL)),
  CHECK ((kind = 'answers') = (definition_id IS NOT NULL)),
  CHECK ((kind IN ('judgement', 'second_opinion')) = (status = 'recorded')),
  CHECK ((status IN ('taken_over', 'rejected')) = (decided_by IS NOT NULL)),
  CHECK ((status IN ('taken_over', 'rejected')) = (decided_at IS NOT NULL)),
  CHECK ((status = 'taken_over') = (result_id IS NOT NULL)),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id)
);
CREATE UNIQUE INDEX ai_suggestion_one_answers ON ai_suggestion
  (tenant_id, version_id, evidence_version_id, definition_id) WHERE status = 'open' AND kind = 'answers';
CREATE UNIQUE INDEX ai_suggestion_one_measure ON ai_suggestion (tenant_id, version_id, requirement_id)
  WHERE status = 'open' AND kind = 'measure';
CREATE INDEX ai_suggestion_list ON ai_suggestion (tenant_id, version_id, requirement_id, seq DESC);
CREATE INDEX ai_suggestion_run ON ai_suggestion (tenant_id, run_id);

CREATE TABLE ai_call (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  version_id      uuid NOT NULL,
  run_id          uuid NOT NULL,
  requirement_id  text CHECK (length(requirement_id) BETWEEN 1 AND 128),
  task            text NOT NULL CHECK (task ~ '^[a-z][a-z0-9_]{0,63}$'),
  model           text NOT NULL CHECK (length(model) BETWEEN 1 AND 128),
  model_version   text NOT NULL CHECK (length(model_version) <= 128),
  prompt_version  text NOT NULL CHECK (length(prompt_version) BETWEEN 1 AND 128),
  prompt_digest   text NOT NULL CHECK (prompt_digest ~ '^[a-f0-9]{64}$'),
  tokens_in       integer NOT NULL CHECK (tokens_in >= 0),
  tokens_out      integer NOT NULL CHECK (tokens_out >= 0),
  -- Millionths of a US dollar.
  cost_micros     bigint NOT NULL CHECK (cost_micros >= 0),
  attempts        integer NOT NULL CHECK (attempts BETWEEN 0 AND 10),
  withheld_units  integer NOT NULL CHECK (withheld_units >= 0),
  latency_ms      integer NOT NULL CHECK (latency_ms >= 0),
  outcome         text NOT NULL CHECK (outcome ~ '^[A-Za-z][A-Za-z0-9_]{0,63}$'),
  created_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id)
);
CREATE INDEX ai_call_run ON ai_call (tenant_id, run_id);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['ai_suggestion', 'ai_call'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;

-- Written only while its run is running, on the run's own version.
CREATE FUNCTION check_ai_record_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id
      AND r.version_id = NEW.version_id AND r.status = 'running') THEN
    RAISE EXCEPTION 'psc:ai_record_run';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER ai_call_insert BEFORE INSERT ON ai_call
  FOR EACH ROW EXECUTE FUNCTION check_ai_record_insert();
CREATE TRIGGER ai_suggestion_run_insert BEFORE INSERT ON ai_suggestion
  FOR EACH ROW EXECUTE FUNCTION check_ai_record_insert();

CREATE FUNCTION check_ai_suggestion_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.status NOT IN ('open', 'recorded') THEN
    RAISE EXCEPTION 'psc:ai_suggestion_invalid';
  END IF;
  IF NEW.kind = 'answers' AND NOT EXISTS (SELECT 1 FROM evidence_mapping m
      WHERE m.tenant_id = NEW.tenant_id AND m.evidence_version_id = NEW.evidence_version_id
        AND m.version_id = NEW.version_id AND m.requirement_id = NEW.requirement_id) THEN
    RAISE EXCEPTION 'psc:ai_suggestion_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER ai_suggestion_insert BEFORE INSERT ON ai_suggestion
  FOR EACH ROW EXECUTE FUNCTION check_ai_suggestion_insert();

CREATE FUNCTION check_ai_suggestion_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF OLD.status <> 'open' OR NEW.status NOT IN ('taken_over', 'rejected', 'replaced')
     OR NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.version_id <> OLD.version_id
     OR NEW.run_id <> OLD.run_id OR NEW.requirement_id <> OLD.requirement_id OR NEW.kind <> OLD.kind
     OR NEW.evidence_version_id IS DISTINCT FROM OLD.evidence_version_id
     OR NEW.definition_id IS DISTINCT FROM OLD.definition_id OR NEW.content <> OLD.content
     OR NEW.created_at <> OLD.created_at THEN
    RAISE EXCEPTION 'psc:ai_suggestion_invalid';
  END IF;
  IF NEW.status IN ('taken_over', 'rejected')
     AND NEW.decided_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  -- What the person created is there, about the same thing, and is this person's.
  IF NEW.status = 'taken_over' AND NOT (CASE NEW.kind
      WHEN 'answers' THEN EXISTS (SELECT 1 FROM evidence_reading r WHERE r.tenant_id = NEW.tenant_id
        AND r.id = NEW.result_id AND r.version_id = NEW.version_id
        AND r.evidence_version_id = NEW.evidence_version_id AND r.definition_id = NEW.definition_id
        AND r.recorded_by = NEW.decided_by)
      ELSE EXISTS (SELECT 1 FROM remediation r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.result_id
        AND r.version_id = NEW.version_id AND r.requirement_id = NEW.requirement_id
        AND r.created_by = NEW.decided_by) END) THEN
    RAISE EXCEPTION 'psc:ai_suggestion_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER ai_suggestion_change BEFORE UPDATE ON ai_suggestion
  FOR EACH ROW EXECUTE FUNCTION check_ai_suggestion_change();
CREATE TRIGGER ai_suggestion_closed_version BEFORE INSERT OR UPDATE ON ai_suggestion
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER ai_suggestion_no_delete BEFORE DELETE ON ai_suggestion
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER ai_call_append_only BEFORE UPDATE OR DELETE ON ai_call
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT ON ai_suggestion, ai_call TO psc_app;
GRANT INSERT (id, tenant_id, version_id, run_id, requirement_id, kind, evidence_version_id, definition_id,
  content, status) ON ai_suggestion TO psc_app;
GRANT UPDATE (status, decided_by, decided_at, result_id) ON ai_suggestion TO psc_app;
GRANT INSERT (id, tenant_id, version_id, run_id, requirement_id, task, model, model_version, prompt_version,
  prompt_digest, tokens_in, tokens_out, cost_micros, attempts, withheld_units, latency_ms, outcome)
  ON ai_call TO psc_app;
