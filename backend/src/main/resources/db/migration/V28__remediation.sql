-- Milestone M3, part 1: measures that fix a gap, and their history (FR-GAP-02/03, ADR-0025 amendment 3).
-- Only adds, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * A measure belongs to one tenant and assessment version and to a requirement of that version. At most one
--     per requirement and version is not closed.
--   * It opens now, or, taken over from an earlier version of the same assessment, when that one opened.
--   * Proof was handed in after the measure opened and is mapped to its requirement on this version.
--   * Only a reported fix is accepted, by the signed-in person, and never by somebody who created the measure,
--     was ever responsible for it or reported it. A closed measure never changes.
--   * The history is only ever added to, by the signed-in person.
--   * Nothing changes on a closed assessment version (gate 20).

CREATE TABLE remediation (
  id                  uuid PRIMARY KEY,
  tenant_id           uuid NOT NULL REFERENCES tenant (id),
  assessment_id       uuid NOT NULL,
  version_id          uuid NOT NULL,
  requirement_id      text NOT NULL,
  carried_from        uuid,
  opened_at           timestamptz NOT NULL,
  -- What was wrong when the measure was created.
  gap_class           text NOT NULL CHECK (gap_class IN ('confirmed_control_failure', 'potential_weakness',
                        'missing_evidence', 'insufficient_testing', 'conflicting_evidence')),
  recommendation      text NOT NULL CHECK (length(recommendation) BETWEEN 1 AND 4000),
  security_impact     text NOT NULL CHECK (length(security_impact) BETWEEN 1 AND 2000),
  priority            text NOT NULL CHECK (priority IN ('critical', 'high', 'medium', 'low')),
  affected_components text[] NOT NULL CHECK (cardinality(affected_components) BETWEEN 1 AND 20),
  owner_user_id       uuid NOT NULL REFERENCES app_user (id),
  due_date            date NOT NULL,
  retest_required     boolean NOT NULL,
  status              text NOT NULL CHECK (status IN ('open', 'in_progress', 'closure_submitted', 'closed')),
  proof_evidence_ids  uuid[] NOT NULL DEFAULT '{}' CHECK (cardinality(proof_evidence_ids) <= 50),
  -- Everybody who created it, was responsible for it or reported it as done.
  involved_user_ids   uuid[] NOT NULL,
  created_by          uuid NOT NULL REFERENCES app_user (id),
  closed_by           uuid REFERENCES app_user (id),
  closed_at           timestamptz,
  row_version         bigint NOT NULL DEFAULT 1,
  created_at          timestamptz NOT NULL DEFAULT now(),
  updated_at          timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id)
    REFERENCES assessment_version (tenant_id, assessment_id, id),
  FOREIGN KEY (tenant_id, carried_from) REFERENCES remediation (tenant_id, id),
  CHECK ((status = 'closed') = (closed_by IS NOT NULL)),
  CHECK ((status = 'closed') = (closed_at IS NOT NULL)),
  CHECK (status NOT IN ('closure_submitted', 'closed') OR cardinality(proof_evidence_ids) >= 1)
);
CREATE UNIQUE INDEX remediation_one_open ON remediation (tenant_id, version_id, requirement_id)
  WHERE status <> 'closed';
CREATE INDEX remediation_list ON remediation (tenant_id, version_id, due_date, id);

ALTER TABLE remediation ENABLE ROW LEVEL SECURITY;
ALTER TABLE remediation FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON remediation
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

CREATE FUNCTION check_remediation_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_earlier remediation%ROWTYPE;
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  NEW.opened_at := now();
  IF NEW.carried_from IS NOT NULL THEN
    SELECT * INTO v_earlier FROM remediation r
      WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.carried_from;
    IF v_earlier.id IS NULL OR v_earlier.assessment_id <> NEW.assessment_id
       OR v_earlier.version_id = NEW.version_id OR v_earlier.requirement_id <> NEW.requirement_id
       OR v_earlier.status = 'closed' OR NOT (v_earlier.involved_user_ids <@ NEW.involved_user_ids) THEN
      RAISE EXCEPTION 'psc:remediation_invalid';
    END IF;
    NEW.opened_at := v_earlier.opened_at;
  END IF;
  IF NEW.status <> 'open' OR NEW.row_version <> 1 OR cardinality(NEW.proof_evidence_ids) <> 0
     OR NOT (ARRAY[NEW.created_by, NEW.owner_user_id] <@ NEW.involved_user_ids)
     OR NOT EXISTS (SELECT 1 FROM requirement_status s WHERE s.tenant_id = NEW.tenant_id
          AND s.version_id = NEW.version_id AND s.requirement_id = NEW.requirement_id)
     OR NOT EXISTS (SELECT 1 FROM membership m
          WHERE m.tenant_id = NEW.tenant_id AND m.user_id = NEW.owner_user_id) THEN
    RAISE EXCEPTION 'psc:remediation_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER remediation_insert BEFORE INSERT ON remediation
  FOR EACH ROW EXECUTE FUNCTION check_remediation_insert();

CREATE FUNCTION check_remediation_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_actor uuid := nullif(current_setting('app.user_id', true), '')::uuid;
BEGIN
  IF OLD.status = 'closed' OR NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id
     OR NEW.assessment_id <> OLD.assessment_id OR NEW.version_id <> OLD.version_id
     OR NEW.requirement_id <> OLD.requirement_id OR NEW.carried_from IS DISTINCT FROM OLD.carried_from
     OR NEW.opened_at <> OLD.opened_at OR NEW.gap_class <> OLD.gap_class
     OR NEW.created_by <> OLD.created_by OR NEW.created_at <> OLD.created_at
     OR NEW.row_version <> OLD.row_version + 1
     OR NOT (OLD.involved_user_ids <@ NEW.involved_user_ids)
     OR NOT (NEW.owner_user_id = ANY (NEW.involved_user_ids)) THEN
    RAISE EXCEPTION 'psc:remediation_invalid';
  END IF;
  -- Whoever sets what has to be done does not judge it, and nobody changes it while it is judged.
  IF (NEW.recommendation, NEW.security_impact, NEW.priority, NEW.affected_components, NEW.owner_user_id,
      NEW.due_date, NEW.retest_required) IS DISTINCT FROM (OLD.recommendation, OLD.security_impact, OLD.priority,
      OLD.affected_components, OLD.owner_user_id, OLD.due_date, OLD.retest_required) THEN
    IF v_actor IS NULL OR NOT (v_actor = ANY (NEW.involved_user_ids)) THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    IF OLD.status = 'closure_submitted' AND NEW.status = 'closure_submitted' OR NEW.status = 'closed' THEN
      RAISE EXCEPTION 'psc:remediation_invalid';
    END IF;
  END IF;
  IF NEW.owner_user_id <> OLD.owner_user_id AND NOT EXISTS (SELECT 1 FROM membership m
      WHERE m.tenant_id = NEW.tenant_id AND m.user_id = NEW.owner_user_id) THEN
    RAISE EXCEPTION 'psc:remediation_invalid';
  END IF;
  IF NEW.status = 'closure_submitted' AND OLD.status <> 'closure_submitted' THEN
    IF v_actor IS NULL OR NOT (v_actor = ANY (NEW.involved_user_ids)) THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    IF EXISTS (SELECT 1 FROM unnest(NEW.proof_evidence_ids) AS p (id) WHERE NOT EXISTS (
        SELECT 1 FROM evidence_version v
          JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
          JOIN evidence_mapping m ON m.tenant_id = v.tenant_id AND m.evidence_version_id = v.id
        WHERE v.tenant_id = NEW.tenant_id AND v.evidence_id = p.id AND u.created_at > NEW.opened_at
          AND m.version_id = NEW.version_id AND m.requirement_id = NEW.requirement_id)) THEN
      RAISE EXCEPTION 'psc:remediation_proof';
    END IF;
  ELSIF NEW.proof_evidence_ids <> OLD.proof_evidence_ids THEN
    -- What was handed in stays as it was reported; the next report replaces it.
    RAISE EXCEPTION 'psc:remediation_invalid';
  END IF;
  IF NEW.status = 'closed' AND (OLD.status <> 'closure_submitted' OR NEW.closed_by IS DISTINCT FROM v_actor
      OR v_actor = ANY (NEW.involved_user_ids)) THEN
    RAISE EXCEPTION 'psc:remediation_closure';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER remediation_change BEFORE UPDATE ON remediation
  FOR EACH ROW EXECUTE FUNCTION check_remediation_change();
CREATE TRIGGER remediation_closed_version BEFORE INSERT OR UPDATE ON remediation
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER remediation_no_delete BEFORE DELETE ON remediation
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- ---------- History ----------
CREATE TABLE remediation_event (
  id              uuid PRIMARY KEY,
  seq             bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  remediation_id  uuid NOT NULL,
  version_id      uuid NOT NULL,
  kind            text NOT NULL CHECK (kind IN ('created', 'carried_over', 'changed', 'submitted', 'accepted',
                    'rejected')),
  -- The names of the changed fields; for owner, due date, priority and status also the new value.
  changes         jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(changes) = 'object'),
  evidence_ids    uuid[] NOT NULL DEFAULT '{}',
  comment         text CHECK (length(comment) BETWEEN 1 AND 4000),
  actor_user_id   uuid NOT NULL REFERENCES app_user (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, remediation_id) REFERENCES remediation (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);
CREATE INDEX remediation_event_list ON remediation_event (tenant_id, remediation_id, seq);

ALTER TABLE remediation_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE remediation_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON remediation_event
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

CREATE FUNCTION check_remediation_event_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.actor_user_id IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM remediation r WHERE r.tenant_id = NEW.tenant_id
      AND r.id = NEW.remediation_id AND r.version_id = NEW.version_id
      -- The history says only what the measure says.
      AND CASE NEW.kind
        WHEN 'submitted' THEN r.status = 'closure_submitted' AND r.proof_evidence_ids = NEW.evidence_ids
        WHEN 'accepted' THEN r.status = 'closed' AND r.closed_by = NEW.actor_user_id
        WHEN 'rejected' THEN r.status = 'open' AND NOT (NEW.actor_user_id = ANY (r.involved_user_ids))
        ELSE true END) THEN
    RAISE EXCEPTION 'psc:remediation_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER remediation_event_insert BEFORE INSERT ON remediation_event
  FOR EACH ROW EXECUTE FUNCTION check_remediation_event_insert();
CREATE TRIGGER remediation_event_closed_version BEFORE INSERT ON remediation_event
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER remediation_event_no_change BEFORE UPDATE OR DELETE ON remediation_event
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT ON remediation, remediation_event TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, requirement_id, carried_from, gap_class,
  recommendation, security_impact, priority, affected_components, owner_user_id, due_date, retest_required,
  status, involved_user_ids, created_by) ON remediation TO psc_app;
GRANT UPDATE (recommendation, security_impact, priority, affected_components, owner_user_id, due_date,
  retest_required, status, proof_evidence_ids, involved_user_ids, closed_by, closed_at, row_version,
  updated_at) ON remediation TO psc_app;
GRANT INSERT (id, tenant_id, remediation_id, version_id, kind, changes, evidence_ids, comment, actor_user_id)
  ON remediation_event TO psc_app;
