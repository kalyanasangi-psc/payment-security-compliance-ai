-- Milestone P1 (FR-ARCH-02, FR-ARCH-04): a run of the AI may add a version that a person has not confirmed yet.
-- The earlier program runs with it but cannot end a scope review (last part of this file).
--
-- Enforced here, independently of the Java code:
--   * A version names a person or a run, never both. The run is a running discovery run of an assessment of this
--     environment.
--   * The AI proposes only on top of what a person decided about, one proposal at a time.
--   * Each part the AI adds is labelled as its inference and names the run and the message or the evidence it was read
--     from. Everything else is exactly as in the version before; the AI changes no part.
--
-- Not enforced here but by Core (ArchitectureService.propose, AiArchitectureProposals): that the version before is
-- the newest one people stand behind, that the AI leaves no part out, and that a call of the AI, which runs with the
-- rights of the person who started the run, decides nothing. A person sees the difference before confirming.

ALTER TABLE architecture_version
  ALTER COLUMN created_by DROP NOT NULL,
  ADD COLUMN run_id uuid,
  ADD FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id),
  ADD CHECK ((created_by IS NULL) <> (run_id IS NULL));
GRANT INSERT (run_id) ON architecture_version TO psc_app;

CREATE OR REPLACE FUNCTION check_architecture_version_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.run_id IS NULL AND NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  -- One after the other with decisions, so that no version is confirmed while a newer one is saved.
  PERFORM pg_advisory_xact_lock(hashtextextended('architecture:' || NEW.environment_id, 0));
  IF NEW.previous_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM architecture_version p
      WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.previous_id
        AND p.environment_id = NEW.environment_id AND p.version_no = NEW.version_no - 1) THEN
    RAISE EXCEPTION 'psc:architecture_previous';
  END IF;
  IF NEW.run_id IS NOT NULL THEN
    IF NOT EXISTS (SELECT 1 FROM agent_run r JOIN assessment a ON a.tenant_id = r.tenant_id AND a.id = r.assessment_id
        WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id AND r.status = 'running' AND r.graph = 'discovery'
          AND a.environment_id = NEW.environment_id) THEN
      RAISE EXCEPTION 'psc:ai_record_run';
    END IF;
    IF NEW.previous_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM architecture_decision d
        WHERE d.tenant_id = NEW.tenant_id AND d.architecture_id = NEW.previous_id) THEN
      RAISE EXCEPTION 'psc:architecture_undecided';
    END IF;
  END IF;
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION check_architecture_part_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  named text[];
  v_previous uuid;
  v_run uuid;
  v_source jsonb;
  v_same boolean;
BEGIN
  SELECT v.previous_id, v.run_id INTO v_previous, v_run FROM architecture_version v WHERE v.tenant_id = NEW.tenant_id
    AND v.id = NEW.architecture_id AND v.txid = pg_current_xact_id() AND v.created_at = transaction_timestamp();
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:architecture_complete';
  END IF;
  EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I p WHERE p.tenant_id = $1 AND p.architecture_id = $2
    AND to_jsonb(p) - ''architecture_id'' = $3)', TG_TABLE_NAME)
    INTO v_same USING NEW.tenant_id, v_previous, to_jsonb(NEW) - 'architecture_id';
  IF NOT v_same AND v_run IS NULL THEN
    -- Nobody can be named as the source of what somebody else records.
    IF NEW.facts IS DISTINCT FROM jsonb_build_array(jsonb_build_object('key', 'recorded', 'value', true,
        'label', 'customer_declaration', 'sources', jsonb_build_array(jsonb_build_object(
          'kind', 'customer_confirmation', 'ref', current_setting('app.user_id', true))))) THEN
      RAISE EXCEPTION 'psc:architecture_source';
    END IF;
  ELSIF NOT v_same THEN
    v_source := NEW.facts #> '{0,sources,1}';
    IF NEW.facts IS DISTINCT FROM jsonb_build_array(jsonb_build_object('key', 'recorded', 'value', true,
        'label', 'ai_inference', 'sources', jsonb_build_array(
          jsonb_build_object('kind', 'ai_inference_run', 'ref', v_run),
          jsonb_build_object('kind', v_source ->> 'kind', 'ref', v_source ->> 'ref'))))
      OR NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = v_run AND (
        (v_source ->> 'kind' = 'chat_message' AND EXISTS (SELECT 1 FROM chat_message m
          WHERE m.tenant_id = r.tenant_id AND m.version_id = r.version_id AND m.role = 'person'
            AND m.id::text = v_source ->> 'ref'))
        OR (v_source ->> 'kind' = 'evidence_record' AND EXISTS (SELECT 1 FROM evidence_mapping m
          JOIN evidence_version e ON e.tenant_id = m.tenant_id AND e.id = m.evidence_version_id
          WHERE m.tenant_id = r.tenant_id AND m.version_id = r.version_id
            AND e.evidence_id::text = v_source ->> 'ref')))) THEN
      RAISE EXCEPTION 'psc:architecture_source';
    END IF;
    -- A part with this id was there before: the AI would change it.
    EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I p WHERE p.tenant_id = $1 AND p.architecture_id = $2
      AND to_jsonb(p) ->> $3 = $4)', TG_TABLE_NAME)
      INTO v_same USING NEW.tenant_id, v_previous, TG_ARGV[0], to_jsonb(NEW) ->> TG_ARGV[0];
    IF v_same THEN
      RAISE EXCEPTION 'psc:architecture_source';
    END IF;
  END IF;
  IF TG_TABLE_NAME = 'architecture_flow' THEN
    named := NEW.path;
  ELSIF TG_TABLE_NAME = 'architecture_boundary' THEN
    named := NEW.members;
  END IF;
  IF EXISTS (SELECT 1 FROM unnest(named) AS n(element) WHERE n.element IS NULL OR NOT EXISTS (
      SELECT 1 FROM architecture_component c WHERE c.tenant_id = NEW.tenant_id
        AND c.architecture_id = NEW.architecture_id AND c.element_id = n.element)) THEN
    RAISE EXCEPTION 'psc:architecture_unknown_element';
  END IF;
  RETURN NEW;
END $$;

-- The same triggers, now with the name of the column that holds the part's id.
DROP TRIGGER architecture_component_insert ON architecture_component;
DROP TRIGGER architecture_relationship_insert ON architecture_relationship;
DROP TRIGGER architecture_flow_insert ON architecture_flow;
DROP TRIGGER architecture_boundary_insert ON architecture_boundary;
CREATE TRIGGER architecture_component_insert BEFORE INSERT ON architecture_component
  FOR EACH ROW EXECUTE FUNCTION check_architecture_part_insert('element_id');
CREATE TRIGGER architecture_relationship_insert BEFORE INSERT ON architecture_relationship
  FOR EACH ROW EXECUTE FUNCTION check_architecture_part_insert('relationship_id');
CREATE TRIGGER architecture_flow_insert BEFORE INSERT ON architecture_flow
  FOR EACH ROW EXECUTE FUNCTION check_architecture_part_insert('flow_id');
CREATE TRIGGER architecture_boundary_insert BEFORE INSERT ON architecture_boundary
  FOR EACH ROW EXECUTE FUNCTION check_architecture_part_insert('boundary_id');

-- Scope review ends only when a person stands behind each component the AI put in scope. What it left out needs an
-- approval anyway. An assessment that is already past the scope review goes on as it is.
ALTER FUNCTION lifecycle_conditions(text, text) RENAME TO lifecycle_conditions_v46;
ALTER FUNCTION lifecycle_condition_holds(uuid, uuid, text) RENAME TO lifecycle_condition_holds_v46;

CREATE FUNCTION lifecycle_conditions(p_from text, p_to text) RETURNS text[] LANGUAGE sql IMMUTABLE
SET search_path = psc, pg_temp AS $$
  SELECT lifecycle_conditions_v46(p_from, p_to)
    || CASE WHEN p_from = 'scope_review' AND p_to = 'applicability' THEN ARRAY['ai_scope_confirmed'] ELSE '{}' END
$$;

CREATE FUNCTION lifecycle_condition_holds(p_tenant uuid, p_version uuid, p_condition text) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path = psc, pg_temp AS $$
BEGIN
  IF p_condition = 'ai_scope_confirmed' THEN
    RETURN NOT EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
      AND s.approval_state <> 'superseded' AND s.decision = 'in' AND s.source = 'ai');
  END IF;
  RETURN lifecycle_condition_holds_v46(p_tenant, p_version, p_condition);
END $$;
REVOKE ALL ON FUNCTION lifecycle_conditions(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION lifecycle_condition_holds(uuid, uuid, text) FROM PUBLIC;
