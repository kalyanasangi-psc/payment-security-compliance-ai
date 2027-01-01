-- Milestone P2, part 1: the evidence plan (FR-EVP-01/02, FR-COV-03, ADR-0025 section 7). Only adds, so the earlier
-- program runs with it. That program does not keep the plan: after going back and forward again, an applicability
-- changed in between is brought up to date by the next change of an applicability in that assessment.
--
-- evidence_plan says that a version was planned at all: without its row the plan was never made (an assessment from
-- before this file), with it a missing entry is an error. evidence_plan_entry has one row per requirement, testing
-- procedure and evidence definition of the pinned pack version. NULL, or an empty list, means "unknown".
--
-- Enforced here, independently of the Java code:
--   * An entry names a requirement of the version and a testing procedure of that requirement.
--   * What the pack says never changes; only owner, component and state do, one row version at a time.
--   * An entry is cancelled only while its requirement has the value "not applicable", and comes back only when it has
--     not. That a person approved this value is the work of guard G7 in Core. Nobody deletes an entry.
--   * That an entry says what the pack says is checked by Core at every step that needs the plan (EvidencePlanKeeper).
--   * Its owner has a membership in the tenant (that it is active, may upload and covers the product is checked by
--     Core only).
--   * Nothing changes on a closed assessment version (gate 20).

CREATE TABLE evidence_plan (
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  version_id  uuid NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, version_id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);

CREATE TABLE evidence_plan_entry (
  id                      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id               uuid NOT NULL REFERENCES tenant (id),
  version_id              uuid NOT NULL,
  -- Order of the catalogue.
  ordinal                 integer NOT NULL,
  requirement_id          text NOT NULL,
  procedure_id            text,
  definition_id           text CHECK (length(definition_id) BETWEEN 1 AND 128),
  standard                text CHECK (length(standard) BETWEEN 1 AND 400),
  evidence_type           text CHECK (length(evidence_type) BETWEEN 1 AND 64),
  sources                 text[] NOT NULL,
  target_component_types  text[] NOT NULL,
  methods                 text[] NOT NULL CHECK (methods <@ ARRAY['automatic', 'manual_upload',
    'prepared_from_verified_information', 'interview', 'observation', 'specialist_testing',
    'laboratory_evaluation']),
  frequency               text CHECK (length(frequency) BETWEEN 1 AND 64),
  coverage                text CHECK (length(coverage) BETWEEN 1 AND 64),
  validity_days           integer CHECK (validity_days >= 1),
  review_required         boolean,
  reviewer_role           text CHECK (length(reviewer_role) BETWEEN 1 AND 100),
  -- Said by a person.
  owner_user_id           uuid REFERENCES app_user (id),
  target_component        text CHECK (length(target_component) BETWEEN 1 AND 128),
  state                   text NOT NULL DEFAULT 'planned' CHECK (state IN ('planned', 'cancelled')),
  row_version             bigint NOT NULL DEFAULT 1,
  created_at              timestamptz NOT NULL DEFAULT now(),
  updated_at              timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  CONSTRAINT evidence_plan_entry_once
    UNIQUE NULLS NOT DISTINCT (tenant_id, version_id, requirement_id, procedure_id, definition_id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES evidence_plan (tenant_id, version_id)
);
CREATE INDEX evidence_plan_entry_list ON evidence_plan_entry (tenant_id, version_id, ordinal, id);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['evidence_plan', 'evidence_plan_entry'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
    EXECUTE format('CREATE TRIGGER %I BEFORE INSERT OR UPDATE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version()', t || '_closed_version', t);
  END LOOP;
END $$;
CREATE TRIGGER evidence_plan_append_only BEFORE UPDATE OR DELETE ON evidence_plan
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_plan_entry_no_delete BEFORE DELETE ON evidence_plan_entry
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE FUNCTION check_evidence_plan_entry_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_pack uuid;
BEGIN
  SELECT s.pack_version_id INTO v_pack FROM requirement_status s
    WHERE s.tenant_id = NEW.tenant_id AND s.version_id = NEW.version_id
      AND s.requirement_id = NEW.requirement_id AND s.applicability <> 'not_applicable';
  IF v_pack IS NULL OR NEW.state <> 'planned' OR NEW.row_version <> 1
     OR NEW.owner_user_id IS NOT NULL OR NEW.target_component IS NOT NULL
     OR (NEW.procedure_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM testing_procedure p
          WHERE p.pack_version_id = v_pack AND p.procedure_id = NEW.procedure_id
            AND p.requirement_id = NEW.requirement_id)) THEN
    RAISE EXCEPTION 'psc:evidence_plan_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_plan_entry_insert BEFORE INSERT ON evidence_plan_entry
  FOR EACH ROW EXECUTE FUNCTION check_evidence_plan_entry_insert();

CREATE FUNCTION check_evidence_plan_entry_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  -- Everything but these five, also columns that are added later.
  IF to_jsonb(NEW) - ARRAY['owner_user_id', 'target_component', 'state', 'row_version', 'updated_at']
       <> to_jsonb(OLD) - ARRAY['owner_user_id', 'target_component', 'state', 'row_version', 'updated_at']
     OR NEW.row_version <> OLD.row_version + 1 THEN
    RAISE EXCEPTION 'psc:evidence_plan_invalid';
  END IF;
  IF NEW.owner_user_id IS DISTINCT FROM OLD.owner_user_id AND NEW.owner_user_id IS NOT NULL
     AND NOT EXISTS (SELECT 1 FROM membership m
       WHERE m.tenant_id = NEW.tenant_id AND m.user_id = NEW.owner_user_id) THEN
    RAISE EXCEPTION 'psc:evidence_plan_invalid';
  END IF;
  IF NEW.state <> OLD.state AND (NEW.state = 'cancelled') <> EXISTS (SELECT 1 FROM requirement_status s
       WHERE s.tenant_id = NEW.tenant_id AND s.version_id = NEW.version_id
         AND s.requirement_id = NEW.requirement_id AND s.applicability = 'not_applicable') THEN
    RAISE EXCEPTION 'psc:evidence_plan_state';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_plan_entry_change BEFORE UPDATE ON evidence_plan_entry
  FOR EACH ROW EXECUTE FUNCTION check_evidence_plan_entry_change();

GRANT SELECT ON evidence_plan, evidence_plan_entry TO psc_app;
GRANT INSERT (tenant_id, version_id) ON evidence_plan TO psc_app;
GRANT INSERT (tenant_id, version_id, ordinal, requirement_id, procedure_id, definition_id, standard, evidence_type,
  sources, target_component_types, methods, frequency, coverage, validity_days, review_required, reviewer_role)
  ON evidence_plan_entry TO psc_app;
GRANT UPDATE (owner_user_id, target_component, state, row_version, updated_at) ON evidence_plan_entry TO psc_app;
