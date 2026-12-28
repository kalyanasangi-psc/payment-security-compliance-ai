-- Milestone M2, part 2: what a person read in a piece of evidence (ADR-0025 amendment 2). Also keeps
-- every comment of a review (end of this file). Only adds, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * A reading belongs to one tenant, evidence version and assessment version, and names requirements that
--     this evidence is mapped to on that version.
--   * Answers are yes/no or whole numbers of at most nine digits, never text: nothing from the evidence is copied,
--     and no card number fits.
--   * The author of a row is the signed-in person.
--   * Whoever contributed the evidence does not record what it shows.
--   * A reading never changes; a later one for the same evidence and definition takes its place.
--   * Nothing is recorded on a closed assessment version (gate 20).

CREATE TABLE evidence_reading (
  id                   uuid PRIMARY KEY,
  -- The order of readings; clocks may step back.
  seq                  bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  evidence_version_id  uuid NOT NULL,
  version_id           uuid NOT NULL,
  definition_id        text NOT NULL CHECK (length(definition_id) BETWEEN 1 AND 128),
  fact_key             text NOT NULL CHECK (fact_key ~ '^[a-z][a-z0-9_]{0,63}$'),
  requirement_ids      text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 50),
  answers              jsonb NOT NULL CHECK (jsonb_typeof(answers) = 'object' AND answers <> '{}'::jsonb),
  -- What a person can do with a file. Interviews, observations and tests have no file to read.
  procedure_types      text[] NOT NULL CHECK (cardinality(procedure_types) >= 1
    AND procedure_types <@ ARRAY['document_review', 'configuration_evidence']),
  -- The day the evidence is from, not the day it was uploaded or read.
  evidence_date        date NOT NULL,
  recorded_by          uuid NOT NULL REFERENCES app_user (id),
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);
CREATE INDEX evidence_reading_latest
  ON evidence_reading (tenant_id, version_id, evidence_version_id, definition_id, seq DESC);

ALTER TABLE evidence_reading ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence_reading FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence_reading
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

CREATE FUNCTION check_evidence_reading_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.recorded_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF EXISTS (SELECT 1 FROM unnest(NEW.requirement_ids) AS r (id) WHERE NOT EXISTS (
        SELECT 1 FROM evidence_mapping m WHERE m.tenant_id = NEW.tenant_id
          AND m.evidence_version_id = NEW.evidence_version_id AND m.version_id = NEW.version_id
          AND m.requirement_id = r.id))
     OR EXISTS (SELECT 1 FROM jsonb_each(NEW.answers) AS a (name, value)
          WHERE a.name !~ '^[a-z][a-z0-9_]{0,63}$'
             OR NOT (jsonb_typeof(a.value) = 'boolean'
                  OR (jsonb_typeof(a.value) = 'number' AND a.value::text ~ '^-?[0-9]{1,9}$')))
     -- One day of tolerance: it is already tomorrow in some time zones.
     OR NEW.evidence_date > (now() AT TIME ZONE 'UTC')::date + 1 THEN
    RAISE EXCEPTION 'psc:evidence_reading_invalid';
  END IF;
  IF EXISTS (SELECT 1 FROM evidence_version v WHERE v.tenant_id = NEW.tenant_id
        AND v.id = NEW.evidence_version_id AND v.collected_by = NEW.recorded_by) THEN
    RAISE EXCEPTION 'psc:evidence_reading_own';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_reading_insert BEFORE INSERT ON evidence_reading
  FOR EACH ROW EXECUTE FUNCTION check_evidence_reading_insert();
CREATE TRIGGER evidence_reading_closed_version BEFORE INSERT ON evidence_reading
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER evidence_reading_no_change BEFORE UPDATE OR DELETE ON evidence_reading
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT ON evidence_reading TO psc_app;
GRANT INSERT (id, tenant_id, evidence_version_id, version_id, definition_id, fact_key, requirement_ids,
  answers, procedure_types, evidence_date, recorded_by) ON evidence_reading TO psc_app;

-- ---------- Comments of a review ----------
-- A request for changes sends the task back to the queue. Its comment was kept on the task, where the next one
-- replaced it; every comment now stays, with who wrote it. The comment of the decision stays on the task.
CREATE TABLE review_comment (
  id          uuid PRIMARY KEY,
  seq         bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  review_id   uuid NOT NULL,
  comment     text NOT NULL CHECK (length(comment) BETWEEN 1 AND 4000),
  written_by  uuid NOT NULL REFERENCES app_user (id),
  created_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, review_id) REFERENCES review_task (tenant_id, id)
);
CREATE INDEX review_comment_review ON review_comment (tenant_id, review_id, seq);

ALTER TABLE review_comment ENABLE ROW LEVEL SECURITY;
ALTER TABLE review_comment FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON review_comment
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

CREATE FUNCTION check_review_comment_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.written_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM review_task t WHERE t.tenant_id = NEW.tenant_id AND t.id = NEW.review_id
      AND t.status IN ('open', 'assigned')) THEN
    RAISE EXCEPTION 'psc:review_not_live';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER review_comment_insert BEFORE INSERT ON review_comment
  FOR EACH ROW EXECUTE FUNCTION check_review_comment_insert();
CREATE TRIGGER review_comment_append_only BEFORE UPDATE OR DELETE ON review_comment
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

GRANT SELECT ON review_comment TO psc_app;
GRANT INSERT (id, tenant_id, review_id, comment, written_by) ON review_comment TO psc_app;
