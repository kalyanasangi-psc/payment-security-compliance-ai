-- Milestone M6, part 2: the confirmation of critical results by a second person (FR-VER-01/03, ADR-0025 amendment 5),
-- what the product itself read next to what a person answered, and the findings of scanner reports. Adds tables,
-- columns and triggers; nothing existing changes, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * A confirmation belongs to an approved review of kind verification_escalation, is made by whoever decided it, and
--     only by somebody who had no part in the evidence, the answers or the conclusion. (That nobody confirms what an
--     AI run of their own proposed is checked in Java.)
--   * It is made on exactly the evidence and answers the conclusion was proposed on, and keeps them.
--   * A critical requirement becomes Satisfied only together with its confirmation: an earlier one does not count.
--   * Findings of a scan are written together with the evidence version they come from, and never change.
--
-- Rollback (forward-only; a later migration would): drop the foreign key of requirement_status, the triggers, functions,
-- columns and tables of this file. Critical requirements that are Satisfied must be reopened first.

-- ---------- What a conclusion rests on ----------
-- The current versions of the evidence, and the answers about them that count.
-- Not a definer: it reads what its caller may read, and names the tenant itself where a definer's trigger calls it.
CREATE FUNCTION evidence_basis(p_tenant uuid, p_version uuid, p_requirement text)
RETURNS TABLE (evidence_versions uuid[], readings uuid[])
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  WITH current_evidence AS (
    SELECT v.id FROM evidence_mapping m
      JOIN evidence_version v ON v.tenant_id = m.tenant_id AND v.id = m.evidence_version_id
      JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id
        AND r.current_version_no = v.version_no
      WHERE m.tenant_id = p_tenant AND m.version_id = p_version AND m.requirement_id = p_requirement)
  SELECT ARRAY(SELECT c.id FROM current_evidence c ORDER BY c.id),
    ARRAY(SELECT g.id FROM evidence_reading g JOIN current_evidence c ON c.id = g.evidence_version_id
      WHERE g.tenant_id = p_tenant AND g.version_id = p_version AND p_requirement = ANY (g.requirement_ids)
        AND NOT EXISTS (SELECT 1 FROM evidence_reading l WHERE l.tenant_id = g.tenant_id
          AND l.evidence_version_id = g.evidence_version_id AND l.version_id = g.version_id
          AND l.definition_id = g.definition_id AND l.seq > g.seq)
      ORDER BY g.id)
$$;
REVOKE ALL ON FUNCTION evidence_basis(uuid, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION evidence_basis(uuid, uuid, text) TO psc_app;

-- The answers a conclusion was made on, like its evidence versions (V35). Null: made before this migration.
ALTER TABLE status_proposal ADD COLUMN readings uuid[];
CREATE OR REPLACE FUNCTION note_evidence_versions() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  SELECT b.evidence_versions, b.readings INTO NEW.evidence_versions, NEW.readings
    FROM evidence_basis(NEW.tenant_id, NEW.version_id, NEW.requirement_id) b;
  RETURN NEW;
END $$;

-- ---------- Confirmations ----------
CREATE TABLE verification_record (
  id                 uuid PRIMARY KEY,
  tenant_id          uuid NOT NULL REFERENCES tenant (id),
  version_id         uuid NOT NULL,
  requirement_id     text NOT NULL,
  review_id          uuid NOT NULL,
  -- The conclusion that was confirmed.
  proposal_id        uuid NOT NULL,
  -- Filled by the trigger.
  evidence_versions  uuid[] NOT NULL,
  readings           uuid[] NOT NULL CHECK (cardinality(readings) >= 1),
  verified_by        uuid NOT NULL REFERENCES app_user (id),
  created_at         timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, version_id, requirement_id, id),
  UNIQUE (tenant_id, review_id),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id),
  FOREIGN KEY (tenant_id, review_id) REFERENCES review_task (tenant_id, id),
  FOREIGN KEY (tenant_id, proposal_id) REFERENCES status_proposal (tenant_id, id)
);

ALTER TABLE requirement_status ADD CONSTRAINT requirement_status_verification
  FOREIGN KEY (tenant_id, version_id, requirement_id, verification_id)
  REFERENCES verification_record (tenant_id, version_id, requirement_id, id);

CREATE FUNCTION check_verification_record() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE
  v_proposal status_proposal%ROWTYPE;
BEGIN
  IF NEW.verified_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  SELECT * INTO v_proposal FROM status_proposal p WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.proposal_id;
  IF v_proposal.id IS NULL OR v_proposal.version_id <> NEW.version_id
     OR v_proposal.requirement_id <> NEW.requirement_id OR v_proposal.dimension <> 'finding'
     OR v_proposal.proposed_value <> 'satisfied'
     OR NOT EXISTS (SELECT 1 FROM review_task t WHERE t.tenant_id = NEW.tenant_id AND t.id = NEW.review_id
       AND t.kind = 'verification_escalation' AND t.status = 'decided' AND t.decision = 'approve'
       AND t.decided_by = NEW.verified_by AND t.version_id = NEW.version_id AND t.subject_ref = NEW.requirement_id
       AND t.payload ->> 'proposalId' = NEW.proposal_id::text) THEN
    RAISE EXCEPTION 'psc:verification_invalid';
  END IF;
  SELECT b.evidence_versions, b.readings INTO NEW.evidence_versions, NEW.readings
    FROM evidence_basis(NEW.tenant_id, NEW.version_id, NEW.requirement_id) b;
  IF NEW.evidence_versions IS DISTINCT FROM v_proposal.evidence_versions
     OR NEW.readings IS DISTINCT FROM v_proposal.readings THEN
    RAISE EXCEPTION 'psc:verification_outdated';
  END IF;
  IF EXISTS (SELECT 1 FROM status_proposal p WHERE p.tenant_id = NEW.tenant_id AND p.version_id = NEW.version_id
        AND p.requirement_id = NEW.requirement_id AND p.dimension IN ('finding', 'evidence_validation')
        AND p.author_id = NEW.verified_by
        -- Whoever confirmed an earlier result had no part in it and may confirm the next one.
        AND NOT (p.source = 'review' AND EXISTS (SELECT 1 FROM requirement_status_history h
          JOIN verification_record r ON r.tenant_id = h.tenant_id AND r.review_id = h.review_id
          WHERE h.tenant_id = p.tenant_id AND h.version_id = p.version_id AND h.proposal_id = p.id)))
     OR EXISTS (SELECT 1 FROM evidence_reading g WHERE g.tenant_id = NEW.tenant_id AND g.version_id = NEW.version_id
        AND NEW.requirement_id = ANY (g.requirement_ids) AND g.recorded_by = NEW.verified_by)
     OR EXISTS (SELECT 1 FROM evidence_mapping m
        JOIN evidence_version v ON v.tenant_id = m.tenant_id AND v.id = m.evidence_version_id
        LEFT JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
        LEFT JOIN evidence_collection_job j ON j.tenant_id = u.tenant_id AND j.id = u.collection_job_id
        LEFT JOIN connection c ON c.tenant_id = j.tenant_id AND c.id = j.connection_id
        LEFT JOIN evidence_collection_plan p ON p.tenant_id = j.tenant_id AND p.id = j.plan_id
        WHERE m.tenant_id = NEW.tenant_id AND m.version_id = NEW.version_id AND m.requirement_id = NEW.requirement_id
          AND (v.collected_by = NEW.verified_by OR c.created_by = NEW.verified_by
            OR NEW.verified_by = ANY (p.planners))) THEN
    RAISE EXCEPTION 'psc:verification_own';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER verification_record_insert BEFORE INSERT ON verification_record
  FOR EACH ROW EXECUTE FUNCTION check_verification_record();
CREATE TRIGGER verification_record_closed_version BEFORE INSERT ON verification_record
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER verification_record_no_change BEFORE UPDATE OR DELETE ON verification_record
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE FUNCTION check_confirmed_result() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM verification_record v WHERE v.tenant_id = NEW.tenant_id
      AND v.version_id = NEW.version_id AND v.requirement_id = NEW.requirement_id AND v.id = NEW.verification_id
      AND v.created_at = now()) THEN
    RAISE EXCEPTION 'psc:verification_missing';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER requirement_status_confirmed BEFORE UPDATE ON requirement_status
  FOR EACH ROW WHEN (NEW.critical AND NEW.finding = 'satisfied'
    AND (OLD.finding IS DISTINCT FROM NEW.finding OR OLD.verification_id IS DISTINCT FROM NEW.verification_id))
  EXECUTE FUNCTION check_confirmed_result();

-- ---------- What the product read itself ----------
-- Next to a person's answers about collected evidence: the values that the pack's mapping found in it.
ALTER TABLE evidence_reading ADD COLUMN collected_answers jsonb
  CHECK (collected_answers IS NULL OR jsonb_typeof(collected_answers) = 'object');
GRANT INSERT (collected_answers) ON evidence_reading TO psc_app;

-- ---------- Scanner reports ----------
CREATE TABLE scan_report (
  id                   uuid PRIMARY KEY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  evidence_version_id  uuid NOT NULL,
  -- A file can hold several reports.
  report_no            integer NOT NULL CHECK (report_no BETWEEN 1 AND 20),
  format               text NOT NULL CHECK (format IN ('sarif', 'trivy', 'cyclonedx')),
  tool                 text CHECK (length(tool) <= 200),
  tool_version         text CHECK (length(tool_version) <= 200),
  -- What the tool says it looked at, and when. Null: the report does not say.
  target               text CHECK (length(target) <= 500),
  scanned_at           timestamptz,
  -- False: the tool says that it did not finish. Null: it does not say.
  completed            boolean,
  -- Components of a parts list; findings in the report, of which some may not be kept.
  components           integer CHECK (components >= 0),
  findings             integer NOT NULL CHECK (findings >= 0),
  not_understood       integer NOT NULL CHECK (not_understood >= 0),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, evidence_version_id, report_no),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id)
);
CREATE TABLE scan_finding (
  tenant_id          uuid NOT NULL REFERENCES tenant (id),
  scan_report_id     uuid NOT NULL,
  -- The most severe first.
  finding_no         integer NOT NULL CHECK (finding_no BETWEEN 1 AND 500),
  rule               text NOT NULL CHECK (length(rule) BETWEEN 1 AND 200),
  title              text CHECK (length(title) <= 300),
  severity           text NOT NULL CHECK (severity IN ('critical', 'high', 'medium', 'low', 'info', 'unknown')),
  component          text CHECK (length(component) <= 300),
  component_version  text CHECK (length(component_version) <= 100),
  fixed_version      text CHECK (length(fixed_version) <= 200),
  place              text CHECK (length(place) <= 500),
  line               integer CHECK (line >= 1),
  PRIMARY KEY (tenant_id, scan_report_id, finding_no),
  FOREIGN KEY (tenant_id, scan_report_id) REFERENCES scan_report (tenant_id, id)
);

-- Only while the evidence version is being written: nothing is added to a report later.
CREATE FUNCTION check_scan_insert() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_TABLE_NAME = 'scan_report' THEN
    PERFORM 1 FROM evidence_version v WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.evidence_version_id
      AND v.created_at = now();
  ELSE
    PERFORM 1 FROM scan_report r JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.id = r.evidence_version_id
      WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.scan_report_id AND v.created_at = now();
  END IF;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:scan_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER scan_report_insert BEFORE INSERT ON scan_report
  FOR EACH ROW EXECUTE FUNCTION check_scan_insert();
CREATE TRIGGER scan_finding_insert BEFORE INSERT ON scan_finding
  FOR EACH ROW EXECUTE FUNCTION check_scan_insert();

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['verification_record', 'scan_report', 'scan_finding'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
  FOREACH t IN ARRAY ARRAY['scan_report', 'scan_finding'] LOOP
    EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change()', t || '_no_change', t);
  END LOOP;
END $$;

GRANT SELECT ON verification_record, scan_report, scan_finding TO psc_app;
GRANT INSERT (id, tenant_id, version_id, requirement_id, review_id, proposal_id, verified_by)
  ON verification_record TO psc_app;
GRANT INSERT ON scan_report, scan_finding TO psc_app;
