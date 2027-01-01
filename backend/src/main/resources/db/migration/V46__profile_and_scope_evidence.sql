-- Milestone P1 (FR-ARCH-05, FR-ARCH-06, FR-SCOPE-01, FR-SCOPE-02, FR-CONT-03): the profile an assessment rests on, and
-- evidence for what is left out of its scope.
--
-- assessment_profile keeps which confirmed architecture version and which facts about the organisation an assessment
-- was last compared with. The newest row of a version counts; rows never change. An assessment from before this file has
-- none until it is brought up to date.
-- scope_decision_evidence names the accepted evidence an exclusion rests on. An exclusion without any cannot be approved.
-- What a change puts in doubt is confirmed again by a second person: a review of the kind change_confirmation.
--
-- Only adds tables. The earlier program runs with it, but can approve no exclusion, because it attaches no evidence.

CREATE TABLE assessment_profile (
  id               uuid PRIMARY KEY,
  seq              bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  version_id       uuid NOT NULL,
  architecture_id  uuid NOT NULL,
  -- The confirmed facts about the environment, by name.
  facts            jsonb NOT NULL CHECK (jsonb_typeof(facts) = 'object'),
  recorded_by      uuid NOT NULL REFERENCES app_user (id),
  created_at       timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, architecture_id) REFERENCES architecture_version (tenant_id, id)
);
CREATE INDEX assessment_profile_latest ON assessment_profile (tenant_id, version_id, seq DESC);

CREATE TABLE scope_decision_evidence (
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  scope_decision_id    uuid NOT NULL,
  evidence_version_id  uuid NOT NULL,
  version_id           uuid NOT NULL,
  added_by             uuid NOT NULL REFERENCES app_user (id),
  created_at           timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, scope_decision_id, evidence_version_id),
  FOREIGN KEY (tenant_id, scope_decision_id) REFERENCES scope_decision (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id)
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['assessment_profile', 'scope_decision_evidence'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
    EXECUTE format('CREATE TRIGGER %I BEFORE INSERT OR UPDATE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version()', t || '_closed_version', t);
    EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change()', t || '_append_only', t);
  END LOOP;
END $$;

-- Only the newest confirmed architecture version of the assessment's own environment, in the name of the person who acts.
CREATE FUNCTION check_assessment_profile_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_environment uuid;
BEGIN
  IF NEW.recorded_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  SELECT s.environment_id INTO v_environment FROM assessment s
    JOIN assessment_version v ON v.tenant_id = s.tenant_id AND v.assessment_id = s.id
    WHERE s.tenant_id = NEW.tenant_id AND v.id = NEW.version_id;
  -- One after the other with saving and confirming (V43): no newer one is confirmed meanwhile.
  PERFORM pg_advisory_xact_lock(hashtextextended('architecture:' || v_environment, 0));
  IF NEW.architecture_id IS DISTINCT FROM (SELECT a.id FROM architecture_version a
      JOIN architecture_decision d ON d.tenant_id = a.tenant_id AND d.architecture_id = a.id AND d.decision = 'confirm'
      WHERE a.tenant_id = NEW.tenant_id AND a.environment_id = v_environment
      ORDER BY a.version_no DESC LIMIT 1) THEN
    RAISE EXCEPTION 'psc:profile_architecture';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER assessment_profile_insert BEFORE INSERT ON assessment_profile
  FOR EACH ROW EXECUTE FUNCTION check_assessment_profile_insert();

-- Evidence counts for an exclusion while it is accepted for this assessment version and not replaced by a newer file.
CREATE FUNCTION scope_evidence_counts(p_tenant uuid, p_version uuid, p_evidence_version uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM evidence_mapping m
    JOIN evidence_version e ON e.tenant_id = m.tenant_id AND e.id = m.evidence_version_id
    JOIN evidence_record r ON r.tenant_id = e.tenant_id AND r.id = e.evidence_id
      AND r.current_version_no = e.version_no
    WHERE m.tenant_id = p_tenant AND m.version_id = p_version AND m.evidence_version_id = p_evidence_version)
$$;

CREATE FUNCTION check_scope_decision_evidence_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.added_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = NEW.tenant_id AND s.id = NEW.scope_decision_id
      AND s.version_id = NEW.version_id AND s.decision = 'out' AND s.approval_state IN ('pending', 'accepted'))
     OR NOT scope_evidence_counts(NEW.tenant_id, NEW.version_id, NEW.evidence_version_id) THEN
    RAISE EXCEPTION 'psc:scope_evidence';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER scope_decision_evidence_insert BEFORE INSERT ON scope_decision_evidence
  FOR EACH ROW EXECUTE FUNCTION check_scope_decision_evidence_insert();

REVOKE ALL ON FUNCTION scope_evidence_counts(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION scope_evidence_counts(uuid, uuid, uuid) TO psc_app;
GRANT SELECT ON assessment_profile, scope_decision_evidence TO psc_app;
GRANT INSERT (id, tenant_id, version_id, architecture_id, facts, recorded_by) ON assessment_profile TO psc_app;
GRANT INSERT (tenant_id, scope_decision_id, evidence_version_id, version_id, added_by)
  ON scope_decision_evidence TO psc_app;

-- As in V45, and: no approval without evidence that counts, nor by whoever attached it or had a part in it
-- (FR-SCOPE-02, FR-IAM-05).
CREATE OR REPLACE FUNCTION decide_scope_decision(p_id uuid, p_review uuid, p_approve boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_actor uuid := nullif(current_setting('app.user_id', true), '')::uuid;
  v_row scope_decision%ROWTYPE;
BEGIN
  SELECT * INTO v_row FROM scope_decision WHERE tenant_id = v_tenant AND id = p_id FOR UPDATE;
  IF NOT FOUND OR p_review IS NULL OR v_row.review_id IS DISTINCT FROM p_review THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_row.approval_state <> 'pending' OR p_approve IS NULL THEN
    RAISE EXCEPTION 'psc:scope_decision_decided';
  END IF;
  IF v_actor IS NULL OR (p_approve AND (v_actor = v_row.proposed_by OR EXISTS (SELECT 1 FROM scope_decision_evidence x
      WHERE x.tenant_id = v_tenant AND x.scope_decision_id = p_id
        AND (x.added_by = v_actor OR contributed_evidence(v_tenant, x.evidence_version_id, v_actor)
          OR EXISTS (SELECT 1 FROM evidence_share s WHERE s.tenant_id = v_tenant AND s.version_id = x.version_id
            AND s.evidence_version_id = x.evidence_version_id AND v_actor IN (s.offered_by, s.decided_by)))))) THEN
    RAISE EXCEPTION 'psc:sod_violation';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM review_task r WHERE r.tenant_id = v_tenant AND r.id = p_review AND r.status = 'decided'
      AND r.kind = 'scope_approval' AND r.version_id = v_row.version_id AND r.subject_type = 'scope_decision'
      AND r.subject_ref = p_id::text AND review_fits(v_tenant, r.version_id, r.assessment_id, r.product_id)
      AND r.decision = CASE WHEN p_approve THEN 'approve' ELSE 'reject' END AND r.decided_by = v_actor) THEN
    RAISE EXCEPTION 'psc:scope_review_required';
  END IF;
  IF p_approve AND v_row.decision = 'out' AND NOT EXISTS (SELECT 1 FROM scope_decision_evidence x
      WHERE x.tenant_id = v_tenant AND x.scope_decision_id = p_id
        AND scope_evidence_counts(v_tenant, v_row.version_id, x.evidence_version_id)) THEN
    RAISE EXCEPTION 'psc:scope_evidence_missing';
  END IF;
  UPDATE scope_decision SET approval_state = CASE WHEN p_approve THEN 'accepted' ELSE 'rejected' END,
      row_version = row_version + 1
    WHERE tenant_id = v_tenant AND id = p_id;
END $$;

ALTER TABLE review_task DROP CONSTRAINT review_task_kind_check;
ALTER TABLE review_task ADD CONSTRAINT review_task_kind_check CHECK (kind IN ('profile_confirmation',
  'scope_approval', 'not_applicable_approval', 'finding_acceptance', 'verification_escalation',
  'test_plan_approval', 'remediation_closure', 'report_approval', 'migration_approval',
  'pack_advisory_review', 'ai_review_request', 'change_confirmation'));

-- The conditions these rules add to the steps of V45, known to the database and checked by it like the others.
ALTER FUNCTION lifecycle_conditions(text, text) RENAME TO lifecycle_conditions_v45;
ALTER FUNCTION lifecycle_condition_holds(uuid, uuid, text) RENAME TO lifecycle_condition_holds_v45;

CREATE FUNCTION lifecycle_conditions(p_from text, p_to text) RETURNS text[] LANGUAGE sql IMMUTABLE
SET search_path = psc, pg_temp AS $$
  SELECT CASE
    WHEN p_from = 'discovery' AND p_to = 'profile_confirmation' THEN ARRAY['architecture_confirmed']
    -- On the way forward from scoping on.
    WHEN p_from IN ('created', 'discovery', 'profile_confirmation', 'approved_readiness')
      OR p_to IN ('discovery', 'scoping', 'cancelled') THEN lifecycle_conditions_v45(p_from, p_to)
    ELSE lifecycle_conditions_v45(p_from, p_to)
      || ARRAY['profile_fixed', 'profile_current', 'changes_confirmed']
      || CASE WHEN p_from <> 'scoping' THEN ARRAY['components_decided'] ELSE '{}' END
      || CASE WHEN p_to IN ('applicability', 'approved_readiness') THEN ARRAY['exclusions_evidenced'] ELSE '{}' END
  END
$$;

-- Only the program can check: whether a fact about the environment changed (profile_current), whether a requirement was
-- decided again after a second person refused it (changes_confirmed), and components only spoken of in the chat.
CREATE FUNCTION lifecycle_condition_holds(p_tenant uuid, p_version uuid, p_condition text) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path = psc, pg_temp AS $$
DECLARE
  -- What the assessment rests on, and the newest confirmed architecture of its environment.
  v_profile uuid := (SELECT p.architecture_id FROM assessment_profile p
    WHERE p.tenant_id = p_tenant AND p.version_id = p_version ORDER BY p.seq DESC LIMIT 1);
  v_newest uuid := (SELECT a.id FROM assessment_version v
    JOIN assessment s ON s.tenant_id = v.tenant_id AND s.id = v.assessment_id
    JOIN architecture_version a ON a.tenant_id = s.tenant_id AND a.environment_id = s.environment_id
    JOIN architecture_decision d ON d.tenant_id = a.tenant_id AND d.architecture_id = a.id AND d.decision = 'confirm'
    WHERE v.tenant_id = p_tenant AND v.id = p_version ORDER BY a.version_no DESC LIMIT 1);
BEGIN
  CASE p_condition
    WHEN 'architecture_confirmed' THEN
      RETURN v_newest IS NOT NULL;
    WHEN 'profile_fixed' THEN
      RETURN v_profile IS NOT NULL;
    WHEN 'profile_current' THEN
      RETURN v_profile IS NOT NULL AND v_profile = v_newest;
    WHEN 'changes_confirmed' THEN
      RETURN NOT EXISTS (SELECT 1 FROM review_task r WHERE r.tenant_id = p_tenant AND r.version_id = p_version
          AND r.kind = 'change_confirmation' AND r.status IN ('open', 'assigned'))
        -- No exclusion stands of which the last word is that it no longer holds.
        AND NOT EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
          AND s.approval_state <> 'superseded' AND (SELECT r.decision FROM review_task r
            WHERE r.tenant_id = p_tenant AND r.version_id = p_version AND r.kind = 'change_confirmation'
              AND r.subject_type = 'scope_decision' AND r.subject_ref = s.id::text AND r.status = 'decided'
            ORDER BY r.decided_at DESC, r.id LIMIT 1) = 'reject');
    WHEN 'components_decided' THEN
      RETURN v_profile IS NOT NULL AND NOT EXISTS (SELECT 1 FROM architecture_component c
        WHERE c.tenant_id = p_tenant AND c.architecture_id = v_profile
          AND NOT EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
            AND s.approval_state <> 'superseded'
            AND (lower(s.component_ref) = lower(c.name) OR upper(s.component_ref) = upper(c.name))));
    WHEN 'exclusions_evidenced' THEN
      RETURN NOT EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND s.approval_state <> 'superseded' AND s.decision = 'out'
        AND NOT EXISTS (SELECT 1 FROM scope_decision_evidence x WHERE x.tenant_id = p_tenant
          AND x.scope_decision_id = s.id AND scope_evidence_counts(p_tenant, p_version, x.evidence_version_id)));
    ELSE
      RETURN lifecycle_condition_holds_v45(p_tenant, p_version, p_condition);
  END CASE;
END $$;
REVOKE ALL ON FUNCTION lifecycle_conditions(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION lifecycle_condition_holds(uuid, uuid, text) FROM PUBLIC;
