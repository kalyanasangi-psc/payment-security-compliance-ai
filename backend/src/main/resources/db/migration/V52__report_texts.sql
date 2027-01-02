-- Milestone P3, part 4 (ADR-0025 amendment 9). Only adds, so the earlier program runs with it.
--
-- report_text: what the AI wrote about the results of a version, for the draft of a report. Core put the numbers in.
-- It belongs to exactly the results it was written about, and it is never changed or deleted by the application.

CREATE TABLE report_text (
  id                   uuid PRIMARY KEY,
  seq                  bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  version_id           uuid NOT NULL,
  run_id               uuid NOT NULL,
  part                 text NOT NULL CHECK (part IN ('overview', 'gaps', 'next_steps')),
  body                 text NOT NULL CHECK (length(body) BETWEEN 1 AND 4000),
  results_fingerprint  text NOT NULL CHECK (results_fingerprint ~ '^[a-f0-9]{64}$'),
  created_by           uuid NOT NULL REFERENCES app_user (id),
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id)
);
CREATE INDEX report_text_latest ON report_text (tenant_id, version_id, results_fingerprint, seq DESC);

ALTER TABLE report_text ENABLE ROW LEVEL SECURITY;
ALTER TABLE report_text FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON report_text
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

-- Only from a run that writes the report of this version, in the name of whoever started it.
CREATE FUNCTION check_report_text() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id
                 AND r.version_id = NEW.version_id AND r.graph = 'reporting' AND r.status = 'running' AND r.initiated_by = NEW.created_by) THEN
    RAISE EXCEPTION 'psc:report_text_invalid';
  END IF;
  NEW.created_at := now();
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION check_report_text() FROM PUBLIC;
CREATE TRIGGER report_text_check BEFORE INSERT ON report_text
  FOR EACH ROW EXECUTE FUNCTION check_report_text();
CREATE TRIGGER report_text_closed_version BEFORE INSERT ON report_text
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER report_text_no_change BEFORE UPDATE OR DELETE ON report_text
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT ON report_text TO psc_app;
GRANT INSERT (id, tenant_id, version_id, run_id, part, body, results_fingerprint, created_by) ON report_text TO psc_app;
