-- Backlog item A1 (FR-SCOPE-04, ADR-0033 amendment 6): the kinds of components come from the pinned compliance pack.
-- Core checks a new value against the pack and marks it category_of_pack. The fixed list of five stays for every other
-- decision: those made before, whose words must not change if a pack uses the same identifier. No row is changed.
--
-- Enforced here, independently of the Java code:
--   * A category has the form of an identifier, or there is none: the pack declares none for the decision.
--   * A decision keeps its category for ever, also "none" (the earlier trigger did not see a change from or to null).
--
-- Rollback (forward-only): an earlier program runs with this file, but its reports fail for a decision without a
-- category and can name a category of a pack wrongly. So going back is safe only while this returns 0, asked by an
-- administrator outside row-level security:
--   SET row_security = off; SELECT count(*) FROM psc.scope_decision WHERE category_of_pack;
-- Otherwise the fault is repaired in a new version. Decisions are never rewritten
-- (documentation/operations/SCOPE_CATEGORIES_ROLLBACK.md).

ALTER TABLE scope_decision ADD COLUMN category_of_pack boolean NOT NULL DEFAULT false;
ALTER TABLE scope_decision DROP CONSTRAINT scope_decision_category_check;
ALTER TABLE scope_decision ALTER COLUMN category DROP NOT NULL;
ALTER TABLE scope_decision ADD CONSTRAINT scope_decision_category_check
  CHECK (CASE WHEN category_of_pack THEN category IS NULL OR category ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$'
              ELSE category IS NOT NULL AND category IN
                ('cde', 'connected_to', 'security_impacting', 'out_of_scope_candidate', 'other') END);

CREATE OR REPLACE FUNCTION check_scope_decision_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.version_id <> OLD.version_id
     OR NEW.component_ref <> OLD.component_ref OR NEW.category IS DISTINCT FROM OLD.category
     OR NEW.category_of_pack <> OLD.category_of_pack OR NEW.decision <> OLD.decision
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
