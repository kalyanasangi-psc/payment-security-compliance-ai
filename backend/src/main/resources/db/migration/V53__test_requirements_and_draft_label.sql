-- Reports: the security tests a standard asks for (FR-STP-01), and the label "AI-generated draft" (FR-REP-03).
-- Tools: none is switched on without a confirmed licence (FR-TEST-02).
--
-- Rollback (forward-only; a later migration would): give every draft its earlier label, drop the reports of the new
-- type, put the earlier functions and checks back and drop the columns. Older reports keep their label.

ALTER TABLE report DROP CONSTRAINT report_report_type_check, DROP CONSTRAINT report_label_check,
  DROP CONSTRAINT report_approval_check;
ALTER TABLE report
  ADD CONSTRAINT report_report_type_check CHECK (report_type IN ('compliance_gap_assessment', 'remediation_plan',
    'requirement_applicability_matrix', 'scope_assessment', 'executive_management', 'security_test_requirement')),
  ADD CONSTRAINT report_label_check CHECK (label IN ('ai_generated_draft', 'internal_readiness', 'customer_reviewed',
    'qualified_assessor_reviewed')),
  ADD CONSTRAINT report_approval_check CHECK ((approved_by IS NULL) = (approved_at IS NULL)
    AND (label NOT IN ('ai_generated_draft', 'internal_readiness') OR approved_by IS NULL)
    AND (label <> 'customer_reviewed' OR approved_by IS NOT NULL));

CREATE OR REPLACE FUNCTION check_report_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  -- The label follows from the content, where Core says whether an AI wrote a part of it (ReportBuilder).
  IF NEW.label <> (CASE WHEN NEW.content::jsonb -> 'limitations' ? 'This report contains text that an AI wrote.'
                     OR EXISTS (SELECT 1 FROM jsonb_array_elements(NEW.content::jsonb -> 'sections') s
                                WHERE s ->> 'sectionId' = 'platform.ai-text')
                   THEN 'ai_generated_draft' ELSE 'internal_readiness' END) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  NEW.created_at := now();
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION check_report_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF (to_jsonb(NEW) - ARRAY['label', 'approved_by', 'approved_at'])
     <> (to_jsonb(OLD) - ARRAY['label', 'approved_by', 'approved_at']) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  IF NEW.approved_by IS DISTINCT FROM OLD.approved_by THEN
    -- The customer's review; a report an assessor signed off keeps that label.
    IF OLD.approved_by IS NOT NULL
       OR NEW.approved_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
       OR NEW.label <> (CASE WHEN OLD.label IN ('ai_generated_draft', 'internal_readiness') THEN 'customer_reviewed'
                        ELSE OLD.label END)
       OR NOT EXISTS (SELECT 1 FROM review_task t WHERE t.tenant_id = NEW.tenant_id AND t.version_id = NEW.version_id
                 AND t.kind = 'report_approval' AND t.subject_ref = NEW.id::text AND t.status = 'decided'
                 AND t.decision = 'approve' AND t.decided_by = NEW.approved_by) THEN
      RAISE EXCEPTION 'psc:report_invalid';
    END IF;
    NEW.approved_at := now();
    RETURN NEW;
  END IF;
  IF OLD.label = 'qualified_assessor_reviewed' OR NEW.label <> 'qualified_assessor_reviewed'
     OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
     OR NOT EXISTS (SELECT 1 FROM assessor_sign_off s WHERE s.tenant_id = NEW.tenant_id AND s.report_id = NEW.id
                    AND s.user_id = nullif(current_setting('app.user_id', true), '')::uuid) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  RETURN NEW;
END $$;

-- Nobody lifts the label of a draft they made themselves, whichever of their accounts they used.
CREATE FUNCTION check_sign_off_of_draft() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM report r JOIN app_user a ON a.id = r.created_by
             JOIN app_user b ON b.id = a.id OR lower(b.email) = lower(a.email)
             WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.report_id AND r.label = 'ai_generated_draft'
               AND b.id = NEW.user_id) THEN
    RAISE EXCEPTION 'psc:report_own_draft';
  END IF;
  RETURN NEW;
END $$;
REVOKE EXECUTE ON FUNCTION check_sign_off_of_draft() FROM PUBLIC;
CREATE TRIGGER assessor_sign_off_of_draft BEFORE INSERT ON assessor_sign_off
  FOR EACH ROW EXECUTE FUNCTION check_sign_off_of_draft();

-- ---------- Tools ----------
-- For which use somebody looked at the licence, and when (LICENSING_REGISTER.md). Both tools that are on were
-- approved by the product owner with milestone M7, for our own practice website only. No tool is confirmed for
-- the systems of customers; that needs legal advice first.
ALTER TABLE security_tool
  ADD COLUMN licence_confirmed_for text CHECK (licence_confirmed_for IN ('own_practice_website', 'customer_systems')),
  ADD COLUMN licence_reviewed_on date;
UPDATE security_tool SET licence_confirmed_for = 'own_practice_website', licence_reviewed_on = DATE '2026-12-30'
  WHERE tool_id IN ('psc-web-check', 'zap');
ALTER TABLE security_tool
  ADD CONSTRAINT security_tool_licence_review_check
    CHECK ((licence_confirmed_for IS NULL) = (licence_reviewed_on IS NULL)),
  ADD CONSTRAINT security_tool_enabled_licence_check
    CHECK (NOT enabled OR (licence_confirmed_for IS NOT NULL AND version IS NOT NULL));
