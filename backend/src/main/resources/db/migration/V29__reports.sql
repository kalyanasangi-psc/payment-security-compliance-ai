-- Milestone M3, part 2: reports (FR-REP-01/02/03/04, ADR-0023 amendment 1). Only adds, so the earlier program
-- runs with it.
--
-- Enforced here, independently of the Java code:
--   * A report is a fixed copy of the results. Its content and checksum never change, and it is never deleted
--     by the application.
--   * It always has a label. A new one is an internal readiness assessment; the only change is to
--     "customer reviewed", once, by the signed-in person who approved the review of this report and did not
--     create it (review_task keeps the requester from deciding). The other labels cannot be set.
--   * It belongs to one tenant and assessment version and is created by the signed-in person.

CREATE TABLE report (
  id                   uuid PRIMARY KEY,
  seq                  bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  assessment_id        uuid NOT NULL,
  version_id           uuid NOT NULL,
  report_type          text NOT NULL CHECK (report_type IN ('compliance_gap_assessment', 'remediation_plan',
                         'requirement_applicability_matrix', 'scope_assessment', 'executive_management')),
  template_id          text NOT NULL CHECK (length(template_id) BETWEEN 1 AND 128),
  title                text NOT NULL CHECK (length(title) BETWEEN 1 AND 200),
  formats              text[] NOT NULL CHECK (cardinality(formats) >= 1 AND formats <@ ARRAY['pdf', 'xlsx', 'json']),
  label                text NOT NULL CHECK (label IN ('internal_readiness', 'customer_reviewed')),
  content              text NOT NULL CHECK (octet_length(content) BETWEEN 2 AND 4194304),
  content_sha256       text NOT NULL CHECK (content_sha256 = encode(sha256(convert_to(content, 'UTF8')), 'hex')),
  -- Of the results it was made from, to say whether they have changed since.
  results_fingerprint  text NOT NULL CHECK (results_fingerprint ~ '^[a-f0-9]{64}$'),
  created_by           uuid NOT NULL REFERENCES app_user (id),
  created_at           timestamptz NOT NULL DEFAULT now(),
  approved_by          uuid REFERENCES app_user (id),
  approved_at          timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id)
    REFERENCES assessment_version (tenant_id, assessment_id, id),
  CHECK ((label = 'customer_reviewed') = (approved_by IS NOT NULL)),
  CHECK ((label = 'customer_reviewed') = (approved_at IS NOT NULL)),
  CHECK (coalesce(approved_by <> created_by, true))
);
CREATE INDEX report_list ON report (tenant_id, assessment_id, seq DESC);
CREATE INDEX report_of_version ON report (tenant_id, version_id, report_type);

ALTER TABLE report ENABLE ROW LEVEL SECURITY;
ALTER TABLE report FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON report
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

CREATE FUNCTION check_report_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NEW.label <> 'internal_readiness' THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  NEW.created_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER report_insert BEFORE INSERT ON report
  FOR EACH ROW EXECUTE FUNCTION check_report_insert();

CREATE FUNCTION check_report_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF OLD.label <> 'internal_readiness' OR NEW.label <> 'customer_reviewed'
     OR NEW.approved_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
     OR (NEW.id, NEW.tenant_id, NEW.assessment_id, NEW.version_id, NEW.report_type, NEW.template_id, NEW.title,
         NEW.formats, NEW.content, NEW.content_sha256, NEW.results_fingerprint, NEW.created_by, NEW.created_at)
        IS DISTINCT FROM
        (OLD.id, OLD.tenant_id, OLD.assessment_id, OLD.version_id, OLD.report_type, OLD.template_id, OLD.title,
         OLD.formats, OLD.content, OLD.content_sha256, OLD.results_fingerprint, OLD.created_by, OLD.created_at) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM review_task t WHERE t.tenant_id = NEW.tenant_id AND t.version_id = NEW.version_id
                 AND t.kind = 'report_approval' AND t.subject_ref = NEW.id::text AND t.status = 'decided'
                 AND t.decision = 'approve' AND t.decided_by = NEW.approved_by) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  NEW.approved_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER report_change BEFORE UPDATE ON report
  FOR EACH ROW EXECUTE FUNCTION check_report_change();
CREATE TRIGGER report_no_delete BEFORE DELETE ON report
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT ON report TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, report_type, template_id, title, formats, label, content,
  content_sha256, results_fingerprint, created_by) ON report TO psc_app;
GRANT UPDATE (label, approved_by, approved_at) ON report TO psc_app;

-- A report of a closed version can still be approved: the approval changes the report, never the version.
CREATE OR REPLACE FUNCTION reject_review_on_closed_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE v_closed timestamptz;
BEGIN
  IF NEW.kind = 'migration_approval' THEN
    RETURN NEW;
  END IF;
  IF NEW.kind = 'report_approval' THEN
    IF NOT EXISTS (SELECT 1 FROM report r WHERE r.tenant_id = NEW.tenant_id AND r.version_id = NEW.version_id
                   AND r.id::text = NEW.subject_ref) THEN
      RAISE EXCEPTION 'psc:report_invalid';
    END IF;
    RETURN NEW;
  END IF;
  SELECT immutable_at INTO v_closed FROM assessment_version
    WHERE tenant_id = NEW.tenant_id AND id = NEW.version_id FOR SHARE;
  IF v_closed IS NOT NULL THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  RETURN NEW;
END $$;

ALTER TABLE review_task DROP CONSTRAINT review_task_subject_type_check;
ALTER TABLE review_task ADD CONSTRAINT review_task_subject_type_check CHECK (subject_type IN ('requirement',
  'scope_decision', 'assessment_version', 'pack_advisory', 'report'));
ALTER TABLE review_task ADD CONSTRAINT review_task_report_subject
  CHECK ((kind = 'report_approval') = (subject_type = 'report'));
