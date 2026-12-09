-- Increment 1.3: assessments, guarded requirement status, lifecycle, scope decisions, review queue
-- (ADR-0025 and amendment 1). All tables are tenant data under FORCE RLS.
--
-- Write paths enforced here, independently of the Java code:
--   * requirement_status is never written directly by psc_app. Rows are created by
--     enumerate_requirement_status() with initial values from the pinned catalogue, and changed only by
--     apply_requirement_transition() / record_requirement_acceptance(), which append history in the
--     same statement. Both run in the caller's tenant (no owner policy on requirement_status).
--   * Versions closed by completion, supersession or cancellation are immutable (gate 20): a trigger
--     refuses every change to their rows.
--   * History, proposals and lifecycle history are append-only; decided review tasks never change.

-- ---------- Assessments and versions ----------
CREATE TABLE assessment (
  id                  uuid PRIMARY KEY,
  tenant_id           uuid NOT NULL REFERENCES tenant (id),
  product_id          uuid NOT NULL,
  environment_id      uuid NOT NULL,
  name                text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  current_version_no  integer NOT NULL CHECK (current_version_no >= 1),
  created_by          uuid NOT NULL REFERENCES app_user (id),
  created_at          timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, environment_id) REFERENCES environment (tenant_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id)
);

CREATE TABLE assessment_version (
  id                     uuid PRIMARY KEY,
  tenant_id              uuid NOT NULL REFERENCES tenant (id),
  assessment_id          uuid NOT NULL,
  version_no             integer NOT NULL CHECK (version_no >= 1),
  supersedes_version_no  integer CHECK (supersedes_version_no IS NULL OR supersedes_version_no < version_no),
  lifecycle_state        text NOT NULL CHECK (lifecycle_state IN ('created', 'discovery', 'profile_confirmation',
    'scoping', 'scope_review', 'applicability', 'planning', 'collection', 'testing_authorization',
    'pending_test_results', 'validation', 'verification', 'gap_analysis', 'reporting', 'remediation',
    'final_review', 'approved_readiness', 'monitoring', 'cancelled')),
  rules_runtime_version  text NOT NULL REFERENCES rules_runtime_version (version),
  pins                   jsonb NOT NULL,
  reason                 text CHECK (reason IS NULL OR length(reason) <= 2000),
  row_version            bigint NOT NULL DEFAULT 1,
  immutable_at           timestamptz,
  closed_reason          text CHECK (closed_reason IN ('completed', 'superseded', 'cancelled')),
  created_by             uuid NOT NULL REFERENCES app_user (id),
  created_at             timestamptz NOT NULL DEFAULT now(),
  CHECK ((immutable_at IS NULL) = (closed_reason IS NULL)),
  CHECK (coalesce(lifecycle_state NOT IN ('approved_readiness', 'monitoring') OR closed_reason IS NOT NULL, false)),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, assessment_id, version_no),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id)
);

-- Pinned pack versions; exactly one per assessment version in Phase 1 (FR-ASM-01).
CREATE TABLE assessment_pack (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  version_id       uuid NOT NULL,
  pack_version_id  uuid NOT NULL REFERENCES pack_version (id),
  PRIMARY KEY (tenant_id, version_id, pack_version_id),
  UNIQUE (tenant_id, version_id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);

-- ---------- Requirement status (seven dimensions + approval + acceptance) ----------
CREATE TABLE requirement_status (
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  version_id           uuid NOT NULL,
  requirement_id       text NOT NULL,
  pack_version_id      uuid NOT NULL,
  critical             boolean NOT NULL,
  ordinal              integer NOT NULL,
  applicability        text NOT NULL CHECK (applicability IN ('undetermined', 'applicable', 'conditionally_applicable',
    'not_applicable_pending_approval', 'not_applicable')),
  evidence_collection  text NOT NULL CHECK (evidence_collection IN ('not_requested', 'requested',
    'partially_collected', 'collected', 'blocked')),
  evidence_validation  text NOT NULL CHECK (evidence_validation IN ('not_validated', 'sufficient', 'insufficient',
    'missing', 'outdated', 'conflicting', 'invalid', 'specialist_review_required')),
  testing              text NOT NULL CHECK (testing IN ('not_required', 'planned', 'awaiting_authorization',
    'authorized', 'running', 'pending_results', 'completed', 'blocked', 'cancelled')),
  finding              text NOT NULL CHECK (finding IN ('not_assessed', 'assessment_in_progress', 'satisfied',
    'not_satisfied', 'insufficient_evidence', 'missing_evidence', 'conflicting_evidence', 'not_applicable',
    'undetermined', 'blocked', 'specialist_review_required', 'assessor_review_required')),
  remediation          text NOT NULL CHECK (remediation IN ('none', 'open', 'in_progress', 'closure_submitted',
    'closed', 'accepted_risk_not_permitted')),
  approval             text NOT NULL CHECK (approval IN ('not_required', 'pending', 'accepted', 'rejected',
    'superseded')),
  accepted_by          uuid REFERENCES app_user (id),
  accepted_at          timestamptz,
  verification_id      uuid,
  row_version          bigint NOT NULL DEFAULT 1,
  updated_at           timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, version_id, requirement_id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (pack_version_id, requirement_id) REFERENCES requirement (pack_version_id, requirement_id),
  CHECK ((accepted_by IS NULL) = (accepted_at IS NULL)),
  -- Database backstop for the schema's allOf rules (G1, G7); the guardrail engine refuses first.
  CHECK (coalesce(finding <> 'satisfied' OR applicability IN ('applicable', 'conditionally_applicable'), false)),
  CHECK (coalesce(finding <> 'not_applicable' OR applicability = 'not_applicable', false)),
  CHECK (coalesce(finding <> 'satisfied' OR evidence_validation = 'sufficient', false)),
  CHECK (coalesce(NOT (finding = 'satisfied' AND critical) OR verification_id IS NOT NULL, false)),
  CHECK (coalesce(NOT (finding = 'satisfied' AND testing = 'blocked'), false))
);
CREATE INDEX requirement_status_order ON requirement_status (tenant_id, version_id, ordinal, requirement_id);

-- Every proposal that was not rejected (rejections are audited): author for SoD (G15), source for G6.
CREATE TABLE status_proposal (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  version_id       uuid NOT NULL,
  requirement_id   text NOT NULL,
  dimension        text NOT NULL CHECK (dimension IN ('applicability', 'evidence_collection', 'evidence_validation',
    'testing', 'finding', 'remediation', 'approval')),
  proposed_value   text NOT NULL CHECK (length(proposed_value) <= 64),
  rationale        text NOT NULL CHECK (length(rationale) <= 4000),
  evidence_ids     uuid[] NOT NULL DEFAULT '{}',
  source           text NOT NULL CHECK (source IN ('human', 'rule', 'ai', 'core', 'review')),
  author_id        uuid REFERENCES app_user (id),
  verdict          text NOT NULL CHECK (verdict IN ('allowed', 'downgraded', 'escalated')),
  resulting_value  text NOT NULL,
  review_id        uuid,
  created_at       timestamptz NOT NULL DEFAULT now(),
  CHECK (coalesce(source NOT IN ('human', 'review') OR author_id IS NOT NULL, false)),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
CREATE INDEX status_proposal_requirement ON status_proposal (tenant_id, version_id, requirement_id, created_at DESC);

CREATE TABLE requirement_status_history (
  id                   uuid PRIMARY KEY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  version_id           uuid NOT NULL,
  requirement_id       text NOT NULL,
  dimension            text NOT NULL,
  from_value           text NOT NULL,
  to_value             text NOT NULL,
  proposed_value       text NOT NULL,
  verdict              text NOT NULL CHECK (verdict IN ('allowed', 'downgraded', 'escalated', 'initial')),
  source               text NOT NULL CHECK (source IN ('human', 'rule', 'ai', 'core', 'review')),
  actor_id             uuid,
  proposal_id          uuid,
  review_id            uuid,
  rule_evaluation_ids  uuid[] NOT NULL DEFAULT '{}',
  reasons              jsonb NOT NULL DEFAULT '[]',
  row_version          bigint NOT NULL,
  created_at           timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
CREATE INDEX requirement_status_history_req ON requirement_status_history (tenant_id, version_id, requirement_id, created_at);

CREATE TABLE lifecycle_history (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  version_id  uuid NOT NULL,
  from_state  text NOT NULL,
  to_state    text NOT NULL,
  actor_id    uuid NOT NULL REFERENCES app_user (id),
  rationale   text CHECK (rationale IS NULL OR length(rationale) <= 4000),
  predicates  jsonb NOT NULL DEFAULT '[]',
  created_at  timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);

-- ---------- Scope decisions (minimal: per component) ----------
CREATE TABLE scope_decision (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  version_id      uuid NOT NULL,
  component_ref   text NOT NULL CHECK (length(component_ref) BETWEEN 1 AND 200),
  category        text NOT NULL CHECK (category IN ('cde', 'connected_to', 'security_impacting',
    'out_of_scope_candidate', 'other')),
  decision        text NOT NULL CHECK (decision IN ('in', 'out')),
  justification   text NOT NULL CHECK (length(justification) BETWEEN 1 AND 4000),
  approval_state  text NOT NULL CHECK (approval_state IN ('not_required', 'pending', 'accepted', 'rejected',
    'superseded')),
  review_id       uuid,
  proposed_by     uuid NOT NULL REFERENCES app_user (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  row_version     bigint NOT NULL DEFAULT 1,
  CHECK (coalesce(decision = 'out' OR approval_state IN ('not_required', 'superseded'), false)),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);
-- One live (not superseded) decision per component and version.
CREATE UNIQUE INDEX scope_decision_live ON scope_decision (tenant_id, version_id, component_ref)
  WHERE approval_state <> 'superseded';

-- ---------- Review queue ----------
CREATE TABLE review_task (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  version_id      uuid NOT NULL,
  assessment_id   uuid NOT NULL,
  -- Product of the assessment: product-scoped memberships see only their products' tasks.
  product_id      uuid NOT NULL,
  kind            text NOT NULL CHECK (kind IN ('profile_confirmation', 'scope_approval', 'not_applicable_approval',
    'finding_acceptance', 'verification_escalation', 'test_plan_approval', 'remediation_closure',
    'report_approval', 'migration_approval', 'pack_advisory_review')),
  subject_type    text NOT NULL CHECK (subject_type IN ('requirement', 'scope_decision', 'assessment_version',
    'pack_advisory')),
  subject_ref     text NOT NULL CHECK (length(subject_ref) BETWEEN 1 AND 200),
  -- Who asked for the decision; may not decide it (FR-IAM-05). Null only for system-raised tasks.
  requested_by    uuid REFERENCES app_user (id),
  payload         jsonb NOT NULL DEFAULT '{}',
  status          text NOT NULL CHECK (status IN ('open', 'assigned', 'decided', 'expired', 'cancelled')),
  assignee_id     uuid REFERENCES app_user (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  due_at          timestamptz NOT NULL,
  expires_at      timestamptz NOT NULL,
  decision        text CHECK (decision IN ('approve', 'reject')),
  rationale       text CHECK (rationale IS NULL OR length(rationale) <= 4000),
  decided_by      uuid REFERENCES app_user (id),
  decided_at      timestamptz,
  requeue_count   integer NOT NULL DEFAULT 0,
  row_version     bigint NOT NULL DEFAULT 1,
  CHECK (coalesce((status = 'assigned') = (assignee_id IS NOT NULL) OR status IN ('decided', 'cancelled'), false)),
  CHECK (coalesce((status = 'decided') = (decision IS NOT NULL AND decided_by IS NOT NULL AND decided_at IS NOT NULL), false)),
  CHECK (coalesce(decided_by IS NULL OR requested_by IS NULL OR decided_by <> requested_by, false)),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id)
);
CREATE INDEX review_task_queue ON review_task (tenant_id, status, due_at);
-- At most one live task per subject and kind.
CREATE UNIQUE INDEX review_task_live ON review_task (tenant_id, version_id, kind, subject_ref)
  WHERE status IN ('open', 'assigned');

-- ---------- RLS ----------
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['assessment', 'assessment_version', 'assessment_pack', 'requirement_status',
      'status_proposal', 'requirement_status_history', 'lifecycle_history', 'scope_decision', 'review_task'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;

-- Owner policies only for the two cross-tenant definer functions below (advisory tasks raised by the
-- pack operator; review requeue run by housekeeping). requirement_status deliberately has none, so
-- the transition functions stay inside the caller's tenant. Because owner policies reach every
-- psc_owner definer, SchemaGuardTest requires every other definer that touches these tables to filter
-- on app.tenant_id (review M4).
CREATE POLICY owner_read_assessments ON assessment FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_read_versions ON assessment_version FOR SELECT TO psc_owner USING (true);
-- Lets the advisory function share-lock versions (row locks need an UPDATE policy); WITH CHECK
-- (false) means the owner can never update a version through it.
CREATE POLICY owner_lock_versions ON assessment_version FOR UPDATE TO psc_owner USING (true) WITH CHECK (false);
CREATE POLICY owner_read_assessment_packs ON assessment_pack FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_insert_review_tasks ON review_task FOR INSERT TO psc_owner WITH CHECK (true);
CREATE POLICY owner_read_review_tasks ON review_task FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_update_review_tasks ON review_task FOR UPDATE TO psc_owner USING (true) WITH CHECK (true);

-- ---------- Append-only and immutability triggers ----------
CREATE FUNCTION reject_assessment_record_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  RAISE EXCEPTION 'psc:append_only %', TG_TABLE_NAME;
END $$;
CREATE TRIGGER status_proposal_append_only BEFORE UPDATE OR DELETE ON status_proposal
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER requirement_status_history_append_only BEFORE UPDATE OR DELETE ON requirement_status_history
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER lifecycle_history_append_only BEFORE UPDATE OR DELETE ON lifecycle_history
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER assessment_pack_append_only BEFORE UPDATE OR DELETE ON assessment_pack
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER requirement_status_no_delete BEFORE DELETE ON requirement_status
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER scope_decision_no_delete BEFORE DELETE ON scope_decision
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER review_task_no_delete BEFORE DELETE ON review_task
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER assessment_version_no_delete BEFORE DELETE ON assessment_version
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- Gate 20: rows of a closed (immutable) version never change. Checked against the version row.
CREATE FUNCTION reject_change_on_closed_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE v_closed timestamptz;
BEGIN
  -- FOR SHARE: serialised with completion, which locks the version row exclusively (review L6).
  SELECT immutable_at INTO v_closed FROM assessment_version
    WHERE tenant_id = NEW.tenant_id AND id = NEW.version_id FOR SHARE;
  IF v_closed IS NOT NULL THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER requirement_status_closed_version BEFORE INSERT OR UPDATE ON requirement_status
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER status_proposal_closed_version BEFORE INSERT ON status_proposal
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER requirement_status_history_closed_version BEFORE INSERT ON requirement_status_history
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER scope_decision_closed_version BEFORE INSERT OR UPDATE ON scope_decision
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
-- A closed version accepts exactly one kind of new task: the request for its next version
-- (reassessment after completion, FR-ASM-06).
CREATE FUNCTION reject_review_on_closed_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE v_closed timestamptz;
BEGIN
  IF NEW.kind = 'migration_approval' THEN
    RETURN NEW;
  END IF;
  SELECT immutable_at INTO v_closed FROM assessment_version
    WHERE tenant_id = NEW.tenant_id AND id = NEW.version_id FOR SHARE;
  IF v_closed IS NOT NULL THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER review_task_closed_version BEFORE INSERT ON review_task
  FOR EACH ROW EXECUTE FUNCTION reject_review_on_closed_version();
CREATE TRIGGER assessment_pack_closed_version BEFORE INSERT ON assessment_pack
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();

-- A closed version may only move approved_readiness -> monitoring; nothing else changes.
CREATE FUNCTION check_assessment_version_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.assessment_id <> OLD.assessment_id
     OR NEW.version_no <> OLD.version_no OR NEW.supersedes_version_no IS DISTINCT FROM OLD.supersedes_version_no
     OR NEW.rules_runtime_version <> OLD.rules_runtime_version OR NEW.pins <> OLD.pins
     OR NEW.reason IS DISTINCT FROM OLD.reason OR NEW.created_by <> OLD.created_by
     OR NEW.created_at <> OLD.created_at THEN
    RAISE EXCEPTION 'psc:version_identity_immutable';
  END IF;
  IF OLD.immutable_at IS NOT NULL THEN
    IF NOT (OLD.lifecycle_state = 'approved_readiness' AND NEW.lifecycle_state = 'monitoring'
            AND NEW.immutable_at = OLD.immutable_at AND NEW.closed_reason = OLD.closed_reason) THEN
      RAISE EXCEPTION 'psc:version_immutable';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER assessment_version_change BEFORE UPDATE ON assessment_version
  FOR EACH ROW EXECUTE FUNCTION check_assessment_version_change();

-- FR-REV-03(c): a decided (granted or refused) review never changes.
CREATE FUNCTION check_review_task_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF OLD.status IN ('decided', 'cancelled') THEN
    RAISE EXCEPTION 'psc:review_closed';
  END IF;
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.version_id <> OLD.version_id
     OR NEW.kind <> OLD.kind OR NEW.subject_type <> OLD.subject_type OR NEW.subject_ref <> OLD.subject_ref
     OR NEW.requested_by IS DISTINCT FROM OLD.requested_by OR NEW.payload <> OLD.payload
     OR NEW.created_at <> OLD.created_at THEN
    RAISE EXCEPTION 'psc:review_identity_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER review_task_change BEFORE UPDATE ON review_task
  FOR EACH ROW EXECUTE FUNCTION check_review_task_change();

-- Only the approval state of a scope decision changes.
CREATE FUNCTION check_scope_decision_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.version_id <> OLD.version_id
     OR NEW.component_ref <> OLD.component_ref OR NEW.category <> OLD.category OR NEW.decision <> OLD.decision
     OR NEW.justification <> OLD.justification OR NEW.proposed_by <> OLD.proposed_by
     OR NEW.created_at <> OLD.created_at OR NEW.review_id IS DISTINCT FROM OLD.review_id
        AND OLD.review_id IS NOT NULL THEN
    RAISE EXCEPTION 'psc:scope_decision_immutable';
  END IF;
  IF OLD.approval_state IN ('accepted', 'rejected', 'superseded') AND NEW.approval_state <> 'superseded' THEN
    RAISE EXCEPTION 'psc:scope_decision_decided';
  END IF;
  -- FR-REV-03(c): a granted approval is superseded only in a new assessment version (review L5).
  IF OLD.approval_state = 'accepted' AND NEW.approval_state = 'superseded' THEN
    RAISE EXCEPTION 'psc:scope_decision_granted';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER scope_decision_change BEFORE UPDATE ON scope_decision
  FOR EACH ROW EXECUTE FUNCTION check_scope_decision_change();

-- ---------- Transition functions (the only writers of requirement_status) ----------
-- Enumerates every assessable requirement of the pinned pack version with initial values
-- (ADR-0025 amendment 1). Deterministic: catalogue order.
CREATE FUNCTION enumerate_requirement_status(p_version uuid) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_pack uuid;
  v_count integer;
BEGIN
  SELECT ap.pack_version_id INTO v_pack FROM assessment_pack ap
    WHERE ap.tenant_id = v_tenant AND ap.version_id = p_version;
  IF v_pack IS NULL THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF EXISTS (SELECT 1 FROM requirement_status WHERE tenant_id = v_tenant AND version_id = p_version) THEN
    RAISE EXCEPTION 'psc:already_enumerated';
  END IF;
  INSERT INTO requirement_status (tenant_id, version_id, requirement_id, pack_version_id, critical, ordinal,
      applicability, evidence_collection, evidence_validation, testing, finding, remediation, approval)
    SELECT v_tenant, p_version, r.requirement_id, r.pack_version_id, r.critical, r.ordinal,
      'undetermined', 'not_requested', 'not_validated', 'not_required', 'not_assessed', 'none', 'not_required'
    FROM requirement r WHERE r.pack_version_id = v_pack AND r.assessable;
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

-- Applies one guarded transition (the verdict was computed by Core's guardrail engine in the same
-- transaction) and appends history. Stale row versions and closed versions are refused.
CREATE FUNCTION apply_requirement_transition(
    p_version uuid, p_requirement text, p_dimension text, p_expected_row_version bigint,
    p_to text, p_proposed text, p_verdict text, p_source text, p_actor uuid,
    p_proposal uuid, p_review uuid, p_rule_evaluations uuid[], p_reasons jsonb, p_verification uuid)
    RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_row requirement_status%ROWTYPE;
  v_from text;
BEGIN
  IF p_verdict NOT IN ('allowed', 'downgraded', 'escalated') THEN
    RAISE EXCEPTION 'psc:invalid_verdict';
  END IF;
  -- Human and review writes are attributed to the signed-in user only (review L8).
  IF p_source IN ('human', 'review')
     AND p_actor IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  SELECT * INTO v_row FROM requirement_status
    WHERE tenant_id = v_tenant AND version_id = p_version AND requirement_id = p_requirement FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_row.row_version <> p_expected_row_version THEN
    RAISE EXCEPTION 'psc:stale_row_version';
  END IF;
  v_from := CASE p_dimension
    WHEN 'applicability' THEN v_row.applicability
    WHEN 'evidence_collection' THEN v_row.evidence_collection
    WHEN 'evidence_validation' THEN v_row.evidence_validation
    WHEN 'testing' THEN v_row.testing
    WHEN 'finding' THEN v_row.finding
    WHEN 'remediation' THEN v_row.remediation
    WHEN 'approval' THEN v_row.approval
    ELSE NULL END;
  IF v_from IS NULL THEN
    RAISE EXCEPTION 'psc:invalid_dimension';
  END IF;
  UPDATE requirement_status SET
    applicability = CASE WHEN p_dimension = 'applicability' THEN p_to ELSE applicability END,
    evidence_collection = CASE WHEN p_dimension = 'evidence_collection' THEN p_to ELSE evidence_collection END,
    evidence_validation = CASE WHEN p_dimension = 'evidence_validation' THEN p_to ELSE evidence_validation END,
    testing = CASE WHEN p_dimension = 'testing' THEN p_to ELSE testing END,
    finding = CASE WHEN p_dimension = 'finding' THEN p_to ELSE finding END,
    remediation = CASE WHEN p_dimension = 'remediation' THEN p_to ELSE remediation END,
    approval = CASE WHEN p_dimension = 'approval' THEN p_to ELSE approval END,
    -- The verification record a critical Satisfied conclusion rests on (G5); cleared otherwise.
    verification_id = CASE WHEN p_dimension <> 'finding' THEN verification_id
                           WHEN p_to = 'satisfied' THEN p_verification ELSE NULL END,
    -- A changed finding invalidates an earlier human acceptance (FR-VAL-06).
    accepted_by = CASE WHEN p_dimension = 'finding' THEN NULL ELSE accepted_by END,
    accepted_at = CASE WHEN p_dimension = 'finding' THEN NULL ELSE accepted_at END,
    row_version = row_version + 1,
    updated_at = now()
  WHERE tenant_id = v_tenant AND version_id = p_version AND requirement_id = p_requirement;
  INSERT INTO requirement_status_history (id, tenant_id, version_id, requirement_id, dimension, from_value,
      to_value, proposed_value, verdict, source, actor_id, proposal_id, review_id, rule_evaluation_ids, reasons,
      row_version)
    VALUES (gen_random_uuid(), v_tenant, p_version, p_requirement, p_dimension, v_from, p_to, p_proposed,
      p_verdict, p_source, p_actor, p_proposal, p_review, coalesce(p_rule_evaluations, '{}'),
      coalesce(p_reasons, '[]'::jsonb), v_row.row_version + 1);
  RETURN v_row.row_version + 1;
END $$;

-- Records (or clears) the per-requirement human acceptance (FR-VAL-06) with history.
CREATE FUNCTION record_requirement_acceptance(
    p_version uuid, p_requirement text, p_expected_row_version bigint, p_actor uuid, p_accept boolean,
    p_reasons jsonb) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_row requirement_status%ROWTYPE;
BEGIN
  SELECT * INTO v_row FROM requirement_status
    WHERE tenant_id = v_tenant AND version_id = p_version AND requirement_id = p_requirement FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_row.row_version <> p_expected_row_version THEN
    RAISE EXCEPTION 'psc:stale_row_version';
  END IF;
  -- Defence in depth for FR-VAL-06 and G15 (review L8).
  IF p_actor IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF p_accept AND v_row.finding NOT IN ('satisfied', 'not_satisfied', 'not_applicable') THEN
    RAISE EXCEPTION 'psc:not_concluded';
  END IF;
  IF p_accept AND EXISTS (SELECT 1 FROM status_proposal sp WHERE sp.tenant_id = v_tenant
      AND sp.version_id = p_version AND sp.requirement_id = p_requirement
      AND sp.dimension IN ('finding', 'evidence_validation') AND sp.author_id = p_actor) THEN
    RAISE EXCEPTION 'psc:sod_violation';
  END IF;
  UPDATE requirement_status SET
    accepted_by = CASE WHEN p_accept THEN p_actor ELSE NULL END,
    accepted_at = CASE WHEN p_accept THEN now() ELSE NULL END,
    row_version = row_version + 1, updated_at = now()
  WHERE tenant_id = v_tenant AND version_id = p_version AND requirement_id = p_requirement;
  INSERT INTO requirement_status_history (id, tenant_id, version_id, requirement_id, dimension, from_value,
      to_value, proposed_value, verdict, source, actor_id, reasons, row_version)
    VALUES (gen_random_uuid(), v_tenant, p_version, p_requirement, 'human_acceptance',
      CASE WHEN v_row.accepted_by IS NULL THEN 'none' ELSE 'accepted' END,
      CASE WHEN p_accept THEN 'accepted' ELSE 'none' END,
      CASE WHEN p_accept THEN 'accepted' ELSE 'none' END,
      'allowed', 'human', p_actor, coalesce(p_reasons, '[]'::jsonb), v_row.row_version + 1);
  RETURN v_row.row_version + 1;
END $$;

-- ---------- Cross-tenant functions ----------
-- FR-PACK-10: the pack operator raises an advisory; every open version pinned to that pack version
-- gets a pack_advisory_review task (one per version and advisory). Returns the number created.
CREATE FUNCTION create_advisory_review_tasks(p_advisory uuid) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_count integer := 0;
  t record;
  v_task uuid;
  v_event uuid;
BEGIN
  FOR t IN
    SELECT v.tenant_id, v.id AS version_id, v.assessment_id, s.product_id
    FROM pack_advisory a
    JOIN assessment_pack ap ON ap.pack_version_id = a.pack_version_id
    JOIN assessment_version v ON v.tenant_id = ap.tenant_id AND v.id = ap.version_id
    JOIN assessment s ON s.tenant_id = v.tenant_id AND s.id = v.assessment_id
    WHERE a.id = p_advisory AND v.immutable_at IS NULL
      -- One task per version and advisory, ever (review L9).
      AND NOT EXISTS (SELECT 1 FROM review_task r WHERE r.tenant_id = v.tenant_id
                      AND r.version_id = v.id AND r.kind = 'pack_advisory_review'
                      AND r.subject_ref = p_advisory::text)
    ORDER BY v.tenant_id, v.id
    FOR SHARE OF v
  LOOP
    v_task := gen_random_uuid();
    v_event := gen_random_uuid();
    INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind, subject_type,
        subject_ref, payload, status, due_at, expires_at)
      VALUES (v_task, t.tenant_id, t.version_id, t.assessment_id, t.product_id, 'pack_advisory_review',
        'pack_advisory', p_advisory::text, '{}'::jsonb, 'open', now() + interval '7 days',
        now() + interval '7 days');
    -- Audited and announced in the tenant like any other task (review M3).
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (t.tenant_id, NULL, 'raiseReviewTask', 'success', 'review_task', v_task::text,
        jsonb_build_object('kind', 'pack_advisory_review', 'subjectType', 'pack_advisory',
          'subjectRef', p_advisory::text, 'versionId', t.version_id::text, 'raisedBy', 'pack_operator'));
    INSERT INTO outbox_event (id, tenant_id, event_type, subject_kind, subject_id, envelope)
      VALUES (v_event, t.tenant_id, 'review.created', 'review_task', v_task::text,
        jsonb_build_object('schemaVersion', '1.0', 'eventId', v_event::text, 'eventType', 'review.created',
          'tenantId', t.tenant_id::text,
          'occurredAt', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'source', 'psc-core', 'subject', jsonb_build_object('kind', 'review_task', 'id', v_task::text),
          'relatedIds', jsonb_build_array(t.assessment_id::text, t.version_id::text),
          'correlationId', 'none', 'idempotencyKey', v_event::text, 'orderingKey', t.tenant_id::text));
    v_count := v_count + 1;
  END LOOP;
  RETURN v_count;
END $$;

-- FR-REV-03(a): assigned requests not decided before expiry return to the queue (unassigned) with a
-- fresh expiry. Bounded batch; returns the number requeued.
CREATE FUNCTION requeue_expired_review_tasks(p_batch integer) RETURNS integer
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  WITH doomed AS (
    SELECT id FROM review_task WHERE status = 'assigned' AND expires_at < now()
    ORDER BY expires_at LIMIT least(greatest(p_batch, 1), 10000) FOR UPDATE SKIP LOCKED),
  requeued AS (
    UPDATE review_task t SET status = 'open', assignee_id = NULL,
      expires_at = greatest(t.due_at, now() + interval '1 day'), requeue_count = t.requeue_count + 1,
      row_version = t.row_version + 1
    FROM doomed d WHERE t.id = d.id
    RETURNING 1)
  SELECT count(*)::integer FROM requeued
$$;

-- ---------- Grants ----------
REVOKE ALL ON FUNCTION enumerate_requirement_status(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION apply_requirement_transition(uuid, text, text, bigint, text, text, text, text, uuid,
  uuid, uuid, uuid[], jsonb, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION record_requirement_acceptance(uuid, text, bigint, uuid, boolean, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION create_advisory_review_tasks(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION requeue_expired_review_tasks(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION enumerate_requirement_status(uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION apply_requirement_transition(uuid, text, text, bigint, text, text, text, text, uuid,
  uuid, uuid, uuid[], jsonb, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION record_requirement_acceptance(uuid, text, bigint, uuid, boolean, jsonb) TO psc_app;
GRANT EXECUTE ON FUNCTION requeue_expired_review_tasks(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION create_advisory_review_tasks(uuid) TO psc_pack_admin;

GRANT SELECT, INSERT ON assessment, assessment_version, assessment_pack TO psc_app;
GRANT UPDATE (current_version_no) ON assessment TO psc_app;
GRANT UPDATE (lifecycle_state, row_version, immutable_at, closed_reason) ON assessment_version TO psc_app;
GRANT SELECT ON requirement_status, requirement_status_history TO psc_app;
GRANT SELECT, INSERT ON status_proposal, lifecycle_history TO psc_app;
GRANT SELECT, INSERT ON scope_decision TO psc_app;
GRANT UPDATE (approval_state, review_id, row_version) ON scope_decision TO psc_app;
GRANT SELECT, INSERT ON review_task TO psc_app;
GRANT UPDATE (status, assignee_id, expires_at, decision, rationale, decided_by, decided_at, row_version)
  ON review_task TO psc_app;
