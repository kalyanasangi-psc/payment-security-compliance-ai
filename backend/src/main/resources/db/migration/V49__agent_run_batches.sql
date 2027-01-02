-- Milestone P3, part 1: a large standard is judged in parts (ADR-0025 amendment 9). Only adds, so the earlier program
-- runs with it: it starts runs without a part, which are for the whole version as before.
--
-- agent_run_requirement: the requirements a run is for, written with the run and never changed. Together with the
-- recorded tool calls it shows for every requirement whether a run has dealt with it.

CREATE TABLE agent_run_requirement (
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  run_id          uuid NOT NULL,
  version_id      uuid NOT NULL,
  requirement_id  text NOT NULL,
  PRIMARY KEY (tenant_id, run_id, requirement_id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
CREATE INDEX agent_run_requirement_version ON agent_run_requirement (tenant_id, version_id, requirement_id);

ALTER TABLE agent_run_requirement ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_run_requirement FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON agent_run_requirement
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

-- Only for a new run of the same version: before its first tool call, by the person it was started for.
CREATE FUNCTION check_agent_run_requirement_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id
      AND r.version_id = NEW.version_id AND r.status = 'running' AND r.segment_no = 1 AND r.tool_calls = 0
      AND r.graph IN ('scoping_applicability', 'validation_gaps')
      AND r.initiated_by = nullif(current_setting('app.user_id', true), '')::uuid) THEN
    RAISE EXCEPTION 'psc:agent_run_requirement_invalid';
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION check_agent_run_requirement_insert() FROM PUBLIC;
CREATE TRIGGER agent_run_requirement_insert BEFORE INSERT ON agent_run_requirement
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_requirement_insert();
CREATE TRIGGER agent_run_requirement_append_only BEFORE UPDATE OR DELETE ON agent_run_requirement
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT, INSERT ON agent_run_requirement TO psc_app;
