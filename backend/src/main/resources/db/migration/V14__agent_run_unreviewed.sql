-- Increment 1.6b (V14): the requirements a run segment left without human review, as the AI service
-- reported them (INTERNAL_TOOL_CONTRACTS.md section 5). Core keeps only requirement ids enumerated on
-- the run's version and stores them here, so that nothing is omitted silently. Additive only: existing
-- rows get NULL.
--
-- Meaning: NULL = the current segment has not reported (it is running, or it ended without an accepted
-- complete_run: crash, refusal, expiry, cancellation); an assessor then treats every requirement of the
-- run as unreviewed. An array (possibly empty) = what the segment's complete_run reported.
--
-- Write path enforced here, independently of the Java code:
--   * The list is set only when a running segment ends (running -> interrupted | completed | failed),
--     in the same update as the status, and reset to NULL only when a resume starts a new segment.
--   * Every element is a requirement enumerated on the run's own version; a one-dimensional array of
--     at most 1000 elements (the graph's batch limit), no duplicates, no NULLs. Identifiers only, never
--     model text.

ALTER TABLE agent_run
  ADD COLUMN unreviewed_requirements text[]
    -- CASE fixes the order: the shape is checked before array_position (1-D arrays only).
    CHECK (CASE
      WHEN unreviewed_requirements IS NULL OR cardinality(unreviewed_requirements) = 0 THEN true
      WHEN array_ndims(unreviewed_requirements) <> 1
        OR array_lower(unreviewed_requirements, 1) <> 1 THEN false
      ELSE cardinality(unreviewed_requirements) <= 1000
        AND array_position(unreviewed_requirements, NULL) IS NULL
    END);

CREATE FUNCTION check_agent_run_unreviewed() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.unreviewed_requirements IS DISTINCT FROM OLD.unreviewed_requirements THEN
    IF NEW.unreviewed_requirements IS NULL THEN
      -- Only a resume (a new segment) forgets the previous segment's report.
      IF NOT (OLD.status = 'interrupted' AND NEW.status = 'running') THEN
        RAISE EXCEPTION 'psc:agent_run_unreviewed_state';
      END IF;
      RETURN NEW;
    END IF;
    IF NOT (OLD.status = 'running' AND NEW.status IN ('interrupted', 'completed', 'failed')) THEN
      RAISE EXCEPTION 'psc:agent_run_unreviewed_state';
    END IF;
    IF cardinality(NEW.unreviewed_requirements) <> (
        SELECT count(DISTINCT u) FROM unnest(NEW.unreviewed_requirements) AS u) THEN
      RAISE EXCEPTION 'psc:agent_run_unreviewed_duplicate';
    END IF;
    IF EXISTS (
        SELECT 1 FROM unnest(NEW.unreviewed_requirements) AS u
        WHERE NOT EXISTS (
          SELECT 1 FROM requirement_status s
          WHERE s.tenant_id = NEW.tenant_id AND s.version_id = NEW.version_id
            AND s.requirement_id = u)) THEN
      RAISE EXCEPTION 'psc:agent_run_unreviewed_unknown';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_unreviewed BEFORE UPDATE ON agent_run
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_unreviewed();

-- A new run has not reported.
CREATE FUNCTION check_agent_run_unreviewed_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.unreviewed_requirements IS NOT NULL THEN
    RAISE EXCEPTION 'psc:agent_run_unreviewed_state';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_unreviewed_insert BEFORE INSERT ON agent_run
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_unreviewed_insert();

GRANT UPDATE (unreviewed_requirements) ON agent_run TO psc_app;
