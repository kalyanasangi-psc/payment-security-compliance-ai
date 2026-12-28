-- Milestone M1, part 2: evidence requests (FR-EVP-03/04, ADR-0010 amendment 16). Adds a table and an
-- optional link from an upload to its request; nothing existing changes, so the earlier program runs with it (it
-- neither makes requests nor moves the status of one when it accepts a file).
--
-- Enforced here, independently of the Java code:
--   * A request belongs to one tenant, assessment and version and names requirements of that version.
--     What was asked never changes; only owner, due date and status do, one row version at a time.
--   * At most one request per evidence definition and version is open (anything but collected).
--   * An upload for a request belongs to the same version, and its requirements are the request's.
--   * A request is collected, or partly, only with an accepted upload; a collected one is opened again before
--     it is blocked. Its owner has a membership in the tenant (that it is active, may upload and covers the
--     product is checked by Core only).
--   * Nothing is requested or changed on a closed assessment version (gate 20).

CREATE TABLE evidence_request (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  assessment_id    uuid NOT NULL,
  version_id       uuid NOT NULL,
  definition_id    text NOT NULL CHECK (length(definition_id) BETWEEN 1 AND 128),
  requirement_ids  text[] NOT NULL CHECK (cardinality(requirement_ids) >= 1),
  owner_user_id    uuid NOT NULL REFERENCES app_user (id),
  due_date         date NOT NULL,
  -- collected: a person says that nothing more is expected. Never that the evidence is sufficient.
  status           text NOT NULL CHECK (status IN ('requested', 'partially_collected', 'collected', 'blocked')),
  blocked_reason   text CHECK (length(blocked_reason) BETWEEN 1 AND 500),
  requested_by     uuid NOT NULL REFERENCES app_user (id),
  row_version      bigint NOT NULL DEFAULT 1,
  created_at       timestamptz NOT NULL DEFAULT now(),
  updated_at       timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id)
    REFERENCES assessment_version (tenant_id, assessment_id, id),
  CHECK ((status = 'blocked') = (blocked_reason IS NOT NULL))
);
CREATE UNIQUE INDEX evidence_request_one_open ON evidence_request (tenant_id, version_id, definition_id)
  WHERE status <> 'collected';
CREATE INDEX evidence_request_list ON evidence_request (tenant_id, assessment_id, due_date, id);

ALTER TABLE evidence_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

CREATE FUNCTION check_evidence_request_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.status <> 'requested' OR NEW.row_version <> 1 OR EXISTS (
      SELECT 1 FROM unnest(NEW.requirement_ids) AS r (id) WHERE NOT EXISTS (
        SELECT 1 FROM requirement_status s WHERE s.tenant_id = NEW.tenant_id
          AND s.version_id = NEW.version_id AND s.requirement_id = r.id)) THEN
    RAISE EXCEPTION 'psc:evidence_request_invalid';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM membership m
      WHERE m.tenant_id = NEW.tenant_id AND m.user_id = NEW.owner_user_id) THEN
    RAISE EXCEPTION 'psc:evidence_request_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_request_insert BEFORE INSERT ON evidence_request
  FOR EACH ROW EXECUTE FUNCTION check_evidence_request_insert();

CREATE FUNCTION check_evidence_request_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.assessment_id <> OLD.assessment_id
     OR NEW.version_id <> OLD.version_id OR NEW.definition_id <> OLD.definition_id
     OR NEW.requirement_ids <> OLD.requirement_ids OR NEW.requested_by <> OLD.requested_by
     OR NEW.created_at <> OLD.created_at OR NEW.row_version <> OLD.row_version + 1 THEN
    RAISE EXCEPTION 'psc:evidence_request_invalid';
  END IF;
  IF NEW.owner_user_id <> OLD.owner_user_id AND NOT EXISTS (SELECT 1 FROM membership m
      WHERE m.tenant_id = NEW.tenant_id AND m.user_id = NEW.owner_user_id) THEN
    RAISE EXCEPTION 'psc:evidence_request_invalid';
  END IF;
  IF (OLD.status = 'collected' AND NEW.status = 'blocked')
     OR (NEW.status IN ('partially_collected', 'collected') AND NOT EXISTS (SELECT 1 FROM evidence_upload u
          WHERE u.tenant_id = NEW.tenant_id AND u.evidence_request_id = NEW.id AND u.stage = 'accepted')) THEN
    RAISE EXCEPTION 'psc:evidence_request_status';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_request_change BEFORE UPDATE ON evidence_request
  FOR EACH ROW EXECUTE FUNCTION check_evidence_request_change();
CREATE TRIGGER evidence_request_closed_version BEFORE INSERT OR UPDATE ON evidence_request
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER evidence_request_no_delete BEFORE DELETE ON evidence_request
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- ---------- Uploads for a request ----------
ALTER TABLE evidence_upload ADD COLUMN evidence_request_id uuid;
ALTER TABLE evidence_upload ADD FOREIGN KEY (tenant_id, evidence_request_id)
  REFERENCES evidence_request (tenant_id, id);
CREATE INDEX evidence_upload_request ON evidence_upload (tenant_id, evidence_request_id)
  WHERE evidence_request_id IS NOT NULL;

CREATE FUNCTION check_evidence_upload_request() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_request evidence_request%ROWTYPE;
BEGIN
  IF TG_OP = 'UPDATE' THEN
    IF NEW.evidence_request_id IS DISTINCT FROM OLD.evidence_request_id THEN
      RAISE EXCEPTION 'psc:upload_identity_immutable';
    END IF;
  ELSIF NEW.evidence_request_id IS NOT NULL THEN
    -- Locked, so that a request being closed at this moment is seen as closed.
    SELECT * INTO v_request FROM evidence_request r
      WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.evidence_request_id FOR SHARE;
    IF v_request.id IS NULL OR v_request.version_id <> NEW.version_id OR v_request.status = 'collected'
       OR NOT (NEW.requirement_ids <@ v_request.requirement_ids) THEN
      RAISE EXCEPTION 'psc:evidence_request_mismatch';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_upload_request BEFORE INSERT OR UPDATE ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION check_evidence_upload_request();

GRANT SELECT ON evidence_request TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, definition_id, requirement_ids, owner_user_id,
  due_date, status, requested_by) ON evidence_request TO psc_app;
GRANT UPDATE (owner_user_id, due_date, status, blocked_reason, row_version, updated_at)
  ON evidence_request TO psc_app;
GRANT INSERT (evidence_request_id) ON evidence_upload TO psc_app;
