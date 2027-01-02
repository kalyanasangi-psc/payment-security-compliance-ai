-- Milestone P3, part 3 (ADR-0025 amendment 9). Only allows more, so the earlier program runs with it.
--
-- ai_suggestion: what the AI says about the evidence and the tests of a requirement. Like a judgement it is recorded
-- and never taken over: the plan is changed by a person, in the plan.
-- agent_run_requirement: a planning run gets a part of the standard, too.
-- look_again: two pieces of evidence answer the same question differently, whatever requirements they serve.

DO $$
DECLARE c record;
BEGIN
  FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'ai_suggestion'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%second_opinion%' LOOP
    EXECUTE format('ALTER TABLE ai_suggestion DROP CONSTRAINT %I', c.conname);
  END LOOP;
  FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'look_again'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%shared_evidence_changed%' LOOP
    EXECUTE format('ALTER TABLE look_again DROP CONSTRAINT %I', c.conname);
  END LOOP;
END $$;

ALTER TABLE ai_suggestion ADD CONSTRAINT ai_suggestion_kind CHECK (kind IN
  ('answers', 'measure', 'judgement', 'second_opinion', 'evidence_plan', 'test_plan'));
ALTER TABLE ai_suggestion ADD CONSTRAINT ai_suggestion_recorded CHECK (
  (kind IN ('judgement', 'second_opinion', 'evidence_plan', 'test_plan')) = (status = 'recorded'));
ALTER TABLE look_again ADD CONSTRAINT look_again_cause CHECK (cause IN
  ('evidence_expired', 'value_changed', 'standard_changed', 'shared_evidence_changed', 'answers_differ'));

-- As in V49, with planning_collection.
CREATE OR REPLACE FUNCTION check_agent_run_requirement_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id
      AND r.version_id = NEW.version_id AND r.status = 'running' AND r.created_at = now()
      AND r.graph IN ('scoping_applicability', 'planning_collection', 'validation_gaps')
      AND r.initiated_by = nullif(current_setting('app.user_id', true), '')::uuid) THEN
    RAISE EXCEPTION 'psc:agent_run_requirement_invalid';
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION check_agent_run_requirement_insert() FROM PUBLIC;
