-- Milestone P2, part 2 (FR-EVP-02, FR-EVP-05, FR-COV-02): interviews and observations that were held, and drafts of
-- documents. Only adds tables, so the earlier program runs with it.
--
-- fieldwork_record says that an interview was held or something was watched, and fieldwork_procedure for which testing
-- procedures. It changes no status and no result; the coverage counts it. fieldwork_withdrawal says that a record should
-- not have been made; it stays visible and no longer counts.
-- draft_document holds texts that people prepare. A draft is no evidence: nothing but the refusal of an upload of the
-- same file reads this table.
--
-- Enforced here, independently of the Java code:
--   * Nothing is changed or deleted. A correction is a new row that names the one it replaces; each is replaced once, by
--     one of the same version and the same method or kind.
--   * Only its author corrects or withdraws an interview or observation, and only one of the two, once.
--   * An interview or observation lies within the last two years, and names 1 to 50 testing procedures that the evidence
--     plan of its version asks for. They are written together with it and never later.
--   * The requirements of a draft belong to its version.
--   * Everything is recorded in the name of the person who acts, and nothing on a closed version (gate 20).

CREATE TABLE fieldwork_record (
  id           uuid PRIMARY KEY,
  tenant_id    uuid NOT NULL REFERENCES tenant (id),
  version_id   uuid NOT NULL,
  method       text NOT NULL CHECK (method IN ('interview', 'observation')),
  held_on      date NOT NULL,
  -- Of an interview: the role of the person spoken to, never a name. Of an observation: what was watched.
  role         text NOT NULL CHECK (length(role) BETWEEN 1 AND 100),
  summary      text NOT NULL CHECK (length(summary) BETWEEN 1 AND 4000),
  recorded_by  uuid NOT NULL REFERENCES app_user (id),
  created_at   timestamptz NOT NULL DEFAULT now(),
  replaces     uuid CHECK (replaces <> id),
  UNIQUE (tenant_id, version_id, method, id),
  UNIQUE (tenant_id, version_id, id),
  CONSTRAINT fieldwork_record_replaced_once UNIQUE (tenant_id, replaces),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  CONSTRAINT fieldwork_record_replaces_same FOREIGN KEY (tenant_id, version_id, method, replaces)
    REFERENCES fieldwork_record (tenant_id, version_id, method, id)
);
CREATE INDEX fieldwork_record_list ON fieldwork_record (tenant_id, version_id, created_at DESC, id DESC);
CREATE INDEX fieldwork_record_author ON fieldwork_record (tenant_id, recorded_by, created_at);

CREATE TABLE fieldwork_procedure (
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  version_id      uuid NOT NULL,
  record_id       uuid NOT NULL,
  requirement_id  text NOT NULL,
  procedure_id    text NOT NULL,
  PRIMARY KEY (tenant_id, record_id, requirement_id, procedure_id),
  FOREIGN KEY (tenant_id, version_id, record_id) REFERENCES fieldwork_record (tenant_id, version_id, id),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
CREATE INDEX fieldwork_procedure_of ON fieldwork_procedure (tenant_id, version_id, requirement_id, procedure_id);

CREATE TABLE fieldwork_withdrawal (
  tenant_id     uuid NOT NULL REFERENCES tenant (id),
  version_id    uuid NOT NULL,
  record_id     uuid NOT NULL,
  reason        text NOT NULL CHECK (length(reason) BETWEEN 1 AND 1000),
  withdrawn_by  uuid NOT NULL REFERENCES app_user (id),
  withdrawn_at  timestamptz NOT NULL DEFAULT now(),
  CONSTRAINT fieldwork_withdrawal_once PRIMARY KEY (tenant_id, record_id),
  FOREIGN KEY (tenant_id, version_id, record_id) REFERENCES fieldwork_record (tenant_id, version_id, id)
);

CREATE TABLE draft_document (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  version_id       uuid NOT NULL,
  kind             text NOT NULL CHECK (kind IN ('policy', 'procedure', 'diagram', 'control_description',
    'questionnaire')),
  title            text NOT NULL CHECK (length(title) BETWEEN 1 AND 200),
  content          text NOT NULL CHECK (length(content) BETWEEN 1 AND 50000),
  requirement_ids  text[] NOT NULL CHECK (cardinality(requirement_ids) <= 50
    AND array_position(requirement_ids, NULL) IS NULL),
  -- Of the file that people download: an upload of the same file is refused.
  file_sha256      text NOT NULL CHECK (file_sha256 ~ '^[a-f0-9]{64}$'),
  created_by       uuid NOT NULL REFERENCES app_user (id),
  created_at       timestamptz NOT NULL DEFAULT now(),
  replaces         uuid CHECK (replaces <> id),
  UNIQUE (tenant_id, version_id, kind, id),
  CONSTRAINT draft_document_replaced_once UNIQUE (tenant_id, replaces),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  CONSTRAINT draft_document_replaces_same FOREIGN KEY (tenant_id, version_id, kind, replaces)
    REFERENCES draft_document (tenant_id, version_id, kind, id)
);
CREATE INDEX draft_document_list ON draft_document (tenant_id, version_id, created_at DESC, id DESC);
CREATE INDEX draft_document_author ON draft_document (tenant_id, created_by, created_at);
CREATE INDEX draft_document_file ON draft_document (tenant_id, file_sha256);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['fieldwork_record', 'fieldwork_procedure', 'fieldwork_withdrawal', 'draft_document'] LOOP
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

CREATE FUNCTION check_fieldwork_record_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_today date := (now() AT TIME ZONE 'UTC')::date;
BEGIN
  IF NEW.recorded_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  -- One day more, because it is already tomorrow for some people.
  IF NEW.held_on > v_today + 1 OR NEW.held_on < v_today - interval '2 years' THEN
    RAISE EXCEPTION 'psc:fieldwork_date';
  END IF;
  IF NEW.replaces IS NOT NULL THEN
    -- Waits for somebody who withdraws the same record right now.
    PERFORM pg_advisory_xact_lock(hashtextextended('fieldwork:' || NEW.replaces, 0));
    IF EXISTS (SELECT 1 FROM fieldwork_record r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.replaces
        AND r.recorded_by <> NEW.recorded_by) THEN
      RAISE EXCEPTION 'psc:fieldwork_not_author';
    END IF;
    IF EXISTS (SELECT 1 FROM fieldwork_withdrawal w WHERE w.tenant_id = NEW.tenant_id
        AND w.record_id = NEW.replaces) THEN
      RAISE EXCEPTION 'psc:fieldwork_withdrawn';
    END IF;
  END IF;
  NEW.created_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER fieldwork_record_insert BEFORE INSERT ON fieldwork_record
  FOR EACH ROW EXECUTE FUNCTION check_fieldwork_record_insert();

CREATE FUNCTION check_fieldwork_withdrawal_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.withdrawn_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  PERFORM pg_advisory_xact_lock(hashtextextended('fieldwork:' || NEW.record_id, 0));
  IF EXISTS (SELECT 1 FROM fieldwork_record r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.record_id
      AND r.recorded_by <> NEW.withdrawn_by) THEN
    RAISE EXCEPTION 'psc:fieldwork_not_author';
  END IF;
  IF EXISTS (SELECT 1 FROM fieldwork_record n WHERE n.tenant_id = NEW.tenant_id AND n.replaces = NEW.record_id) THEN
    RAISE EXCEPTION 'psc:fieldwork_replaced';
  END IF;
  NEW.withdrawn_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER fieldwork_withdrawal_insert BEFORE INSERT ON fieldwork_withdrawal
  FOR EACH ROW EXECUTE FUNCTION check_fieldwork_withdrawal_insert();

CREATE FUNCTION check_fieldwork_procedure_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  -- now() is the beginning of the transaction: a record of an earlier one gets no more procedures.
  IF NOT EXISTS (SELECT 1 FROM fieldwork_record r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.record_id
      AND r.created_at = now()) THEN
    RAISE EXCEPTION 'psc:fieldwork_late';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM evidence_plan_entry e WHERE e.tenant_id = NEW.tenant_id
      AND e.version_id = NEW.version_id AND e.requirement_id = NEW.requirement_id
      AND e.procedure_id = NEW.procedure_id AND e.state = 'planned') THEN
    RAISE EXCEPTION 'psc:fieldwork_not_planned';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER fieldwork_procedure_insert BEFORE INSERT ON fieldwork_procedure
  FOR EACH ROW EXECUTE FUNCTION check_fieldwork_procedure_insert();

-- At commit, because the procedures are written after the record.
CREATE FUNCTION check_fieldwork_record_procedures() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF (SELECT count(*) FROM fieldwork_procedure p WHERE p.tenant_id = NEW.tenant_id AND p.record_id = NEW.id)
      NOT BETWEEN 1 AND 50 THEN
    RAISE EXCEPTION 'psc:fieldwork_procedures';
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER fieldwork_record_procedures AFTER INSERT ON fieldwork_record
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_fieldwork_record_procedures();

CREATE FUNCTION check_draft_document_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  -- Distinct requirements of the version: every name is found, and none twice.
  IF cardinality(NEW.requirement_ids) <> (SELECT count(*) FROM requirement_status s WHERE s.tenant_id = NEW.tenant_id
      AND s.version_id = NEW.version_id AND s.requirement_id = ANY (NEW.requirement_ids)) THEN
    RAISE EXCEPTION 'psc:draft_requirement';
  END IF;
  NEW.created_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER draft_document_insert BEFORE INSERT ON draft_document
  FOR EACH ROW EXECUTE FUNCTION check_draft_document_insert();

GRANT SELECT ON fieldwork_record, fieldwork_procedure, fieldwork_withdrawal, draft_document TO psc_app;
GRANT INSERT (id, tenant_id, version_id, method, held_on, role, summary, recorded_by, replaces)
  ON fieldwork_record TO psc_app;
GRANT INSERT (tenant_id, version_id, record_id, requirement_id, procedure_id) ON fieldwork_procedure TO psc_app;
GRANT INSERT (tenant_id, version_id, record_id, reason, withdrawn_by) ON fieldwork_withdrawal TO psc_app;
GRANT INSERT (id, tenant_id, version_id, kind, title, content, requirement_ids, file_sha256, created_by, replaces)
  ON draft_document TO psc_app;
