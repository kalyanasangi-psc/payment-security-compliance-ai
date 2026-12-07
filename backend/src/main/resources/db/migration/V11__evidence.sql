-- Increment 1.5b: Core evidence module (ADR-0010 rev 3 and amendment 2). All tables are tenant data
-- under FORCE RLS; psc_app is the only grantee.
--
-- Write paths enforced here, independently of the Java code:
--   * An upload record pins tenant, assessment and assessment version when it is created; the
--     pipeline never supplies them. Its stage moves only along one-time forward edges
--     (created -> received -> scanned -> parsed -> accepted; any non-terminal stage -> rejected or
--     failed), each stage's columns are written once, and terminal rows never change.
--   * Evidence versions and mappings are immutable / append-only; a record's current version number
--     only increases. Uploads and mappings are refused on a closed assessment version (gate 20).
--   * A version needs a parsed upload of the same tenant and assessment, an upload becomes accepted
--     only with that version, and a mapping only targets the upload's pinned version and requested
--     requirements. Object keys lie under <tenant>/<upload>/ (review 1.5b M1).
--   * The pipeline learns an upload's tenant only through evidence_upload_tenant(), which returns
--     the tenant id and nothing else.

-- ---------- Uploads ----------
-- Lets an upload reference its assessment and version together (the version belongs to the
-- assessment). id is the primary key, so the new key adds no constraint on existing rows.
ALTER TABLE assessment_version ADD CONSTRAINT assessment_version_tenant_assessment_id
  UNIQUE (tenant_id, assessment_id, id);

CREATE TABLE evidence_upload (
  id                   uuid PRIMARY KEY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  assessment_id        uuid NOT NULL,
  version_id           uuid NOT NULL,
  requirement_ids      text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 50),
  uploaded_by          uuid NOT NULL REFERENCES app_user (id),
  -- Scrubbed display name; cleared when the content is rejected (only hash, size, type and reason
  -- are kept, ADR-0010).
  file_name            text CHECK (file_name IS NULL OR length(file_name) BETWEEN 1 AND 255),
  content_type         text NOT NULL CHECK (length(content_type) BETWEEN 3 AND 100),
  size_bytes           bigint NOT NULL CHECK (size_bytes BETWEEN 1 AND 209715200),
  -- Server-generated quarantine key <tenant>/<upload>/<uuid>.
  object_key           text NOT NULL UNIQUE CHECK (length(object_key) <= 512),
  stage                text NOT NULL CHECK (stage IN ('created', 'received', 'scanned', 'parsed',
    'accepted', 'rejected', 'failed')),
  received_at          timestamptz,
  received_sha256      text CHECK (received_sha256 ~ '^[a-f0-9]{64}$'),
  received_size_bytes  bigint CHECK (received_size_bytes BETWEEN 1 AND 209715200),
  scanned_at           timestamptz,
  scanner_version      text CHECK (length(scanner_version) BETWEEN 1 AND 64),
  parsed_at            timestamptz,
  parser_version       text CHECK (length(parser_version) BETWEEN 1 AND 64),
  accepted_at          timestamptz,
  dlp_ruleset_version  text CHECK (length(dlp_ruleset_version) BETWEEN 1 AND 32),
  evidence_id          uuid,
  rejected_at          timestamptz,
  rejection_stage      text CHECK (rejection_stage IN ('scan', 'parse', 'dlp')),
  rejection_reason     text CHECK (rejection_reason ~ '^[a-z][a-z0-9_]{0,63}$'),
  original_sha256      text CHECK (original_sha256 ~ '^[a-f0-9]{64}$'),
  failed_at            timestamptz,
  failure_reason       text CHECK (failure_reason ~ '^[a-z][a-z0-9_]{0,63}$'),
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id)
    REFERENCES assessment_version (tenant_id, assessment_id, id),
  -- The quarantine key lies under the upload's own tenant and id.
  CHECK (coalesce(starts_with(object_key, tenant_id::text || '/' || id::text || '/'), false)),
  -- Each stage's columns are written together, only from that stage on, and kept afterwards.
  CHECK ((received_at IS NULL) = (received_sha256 IS NULL)
    AND (received_at IS NULL) = (received_size_bytes IS NULL)),
  CHECK (coalesce(stage <> 'created' OR received_at IS NULL, false)),
  CHECK (coalesce(stage IN ('created', 'failed') OR received_at IS NOT NULL, false)),
  CHECK ((scanned_at IS NULL) = (scanner_version IS NULL)),
  CHECK (coalesce(stage NOT IN ('created', 'received') OR scanned_at IS NULL, false)),
  CHECK (coalesce(stage NOT IN ('scanned', 'parsed', 'accepted') OR scanned_at IS NOT NULL, false)),
  CHECK ((parsed_at IS NULL) = (parser_version IS NULL)),
  CHECK (coalesce(stage NOT IN ('created', 'received', 'scanned') OR parsed_at IS NULL, false)),
  CHECK (coalesce(stage NOT IN ('parsed', 'accepted') OR parsed_at IS NOT NULL, false)),
  CHECK ((accepted_at IS NULL) = (dlp_ruleset_version IS NULL)
    AND (accepted_at IS NULL) = (evidence_id IS NULL)),
  CHECK (coalesce((stage = 'accepted') = (accepted_at IS NOT NULL), false)),
  CHECK ((rejected_at IS NULL) = (rejection_stage IS NULL)
    AND (rejected_at IS NULL) = (rejection_reason IS NULL)
    AND (rejected_at IS NULL) = (original_sha256 IS NULL)),
  CHECK (coalesce((stage = 'rejected') = (rejected_at IS NOT NULL), false)),
  CHECK (coalesce(stage <> 'rejected' OR file_name IS NULL, false)),
  CHECK ((failed_at IS NULL) = (failure_reason IS NULL)),
  CHECK (coalesce((stage = 'failed') = (failed_at IS NOT NULL), false))
);
CREATE INDEX evidence_upload_assessment ON evidence_upload (tenant_id, assessment_id, created_at);

-- ---------- Records, versions, mappings ----------
CREATE TABLE evidence_record (
  id                  uuid PRIMARY KEY,
  tenant_id           uuid NOT NULL REFERENCES tenant (id),
  assessment_id       uuid NOT NULL,
  current_version_no  integer NOT NULL CHECK (current_version_no >= 1),
  created_at          timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id)
);

ALTER TABLE evidence_upload ADD FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id);

CREATE TABLE evidence_version (
  id                 uuid PRIMARY KEY,
  tenant_id          uuid NOT NULL REFERENCES tenant (id),
  evidence_id        uuid NOT NULL,
  version_no         integer NOT NULL CHECK (version_no >= 1),
  upload_id          uuid NOT NULL,
  -- Evidence-bucket key written by the DLP stage, under <tenant>/<upload>/.
  object_key         text NOT NULL CHECK (length(object_key) BETWEEN 1 AND 512),
  integrity_sha256   text NOT NULL CHECK (integrity_sha256 ~ '^[a-f0-9]{64}$'),
  classification     text NOT NULL CHECK (classification IN ('public', 'internal', 'confidential',
    'restricted')),
  trust_level        text NOT NULL CHECK (trust_level IN ('T0_ai_generated_draft',
    'T1_customer_declaration', 'T2_manual_upload', 'T3_automated_scanner', 'T4_direct_system_api',
    'T5_signed_report', 'T6_assessor_observation', 'T7_laboratory_report')),
  collection_method  text NOT NULL CHECK (collection_method IN ('automatic', 'manual_upload',
    'prepared_from_verified_information', 'interview', 'observation', 'specialist_testing',
    'laboratory_evaluation')),
  collected_by       uuid REFERENCES app_user (id),
  -- The evidence-record.schema.json fields Core derives (no evidence content).
  provenance         jsonb NOT NULL CHECK (jsonb_typeof(provenance) = 'object'),
  created_at         timestamptz NOT NULL DEFAULT now(),
  CHECK (coalesce(starts_with(object_key, tenant_id::text || '/' || upload_id::text || '/'), false)),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, evidence_id, version_no),
  UNIQUE (tenant_id, upload_id),
  FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id),
  FOREIGN KEY (tenant_id, upload_id) REFERENCES evidence_upload (tenant_id, id)
);

CREATE TABLE evidence_mapping (
  id                   uuid PRIMARY KEY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  evidence_version_id  uuid NOT NULL,
  version_id           uuid NOT NULL,
  requirement_id       text NOT NULL,
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, evidence_version_id, version_id, requirement_id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id),
  -- Only requirements enumerated for the pinned assessment version.
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
CREATE INDEX evidence_mapping_requirement ON evidence_mapping (tenant_id, version_id, requirement_id);

-- ---------- RLS ----------
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['evidence_upload', 'evidence_record', 'evidence_version',
      'evidence_mapping'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;

-- The one cross-tenant read (evidence_upload_tenant below). Owner policies reach every psc_owner
-- definer; SchemaGuardTest allows only that function to touch the evidence tables.
CREATE POLICY owner_read_upload_tenant ON evidence_upload FOR SELECT TO psc_owner USING (true);

-- ---------- Triggers ----------
-- A new upload starts at 'created' with no stage results (review 1.5b M1a).
CREATE FUNCTION check_evidence_upload_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.stage <> 'created' OR num_nonnulls(NEW.received_at, NEW.received_sha256,
       NEW.received_size_bytes, NEW.scanned_at, NEW.scanner_version, NEW.parsed_at,
       NEW.parser_version, NEW.accepted_at, NEW.dlp_ruleset_version, NEW.evidence_id,
       NEW.rejected_at, NEW.rejection_stage, NEW.rejection_reason, NEW.original_sha256,
       NEW.failed_at, NEW.failure_reason) > 0 THEN
    RAISE EXCEPTION 'psc:upload_stage_order';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_upload_insert BEFORE INSERT ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION check_evidence_upload_insert();

-- One-time forward stage transitions; identity columns never change; terminal rows never change.
CREATE FUNCTION check_evidence_upload_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.assessment_id <> OLD.assessment_id
     OR NEW.version_id <> OLD.version_id OR NEW.requirement_ids <> OLD.requirement_ids
     OR NEW.uploaded_by <> OLD.uploaded_by OR NEW.content_type <> OLD.content_type
     OR NEW.size_bytes <> OLD.size_bytes OR NEW.object_key <> OLD.object_key
     OR NEW.created_at <> OLD.created_at THEN
    RAISE EXCEPTION 'psc:upload_identity_immutable';
  END IF;
  IF OLD.stage IN ('accepted', 'rejected', 'failed') THEN
    RAISE EXCEPTION 'psc:upload_terminal';
  END IF;
  IF NOT ((OLD.stage = 'created' AND NEW.stage = 'received')
       OR (OLD.stage = 'received' AND NEW.stage = 'scanned')
       OR (OLD.stage = 'scanned' AND NEW.stage = 'parsed')
       OR (OLD.stage = 'parsed' AND NEW.stage = 'accepted')
       OR NEW.stage = 'failed'
       OR (NEW.stage = 'rejected' AND (
              (NEW.rejection_stage = 'scan' AND OLD.stage = 'received')
           OR (NEW.rejection_stage = 'parse' AND OLD.stage = 'scanned')
           OR (NEW.rejection_stage = 'dlp' AND OLD.stage = 'parsed')))) THEN
    RAISE EXCEPTION 'psc:upload_stage_order';
  END IF;
  -- Each stage's columns are written once.
  IF (OLD.received_at IS NOT NULL AND NEW.received_at IS DISTINCT FROM OLD.received_at)
     OR (OLD.received_sha256 IS NOT NULL AND NEW.received_sha256 IS DISTINCT FROM OLD.received_sha256)
     OR (OLD.received_size_bytes IS NOT NULL
         AND NEW.received_size_bytes IS DISTINCT FROM OLD.received_size_bytes)
     OR (OLD.scanned_at IS NOT NULL AND NEW.scanned_at IS DISTINCT FROM OLD.scanned_at)
     OR (OLD.scanner_version IS NOT NULL AND NEW.scanner_version IS DISTINCT FROM OLD.scanner_version)
     OR (OLD.parsed_at IS NOT NULL AND NEW.parsed_at IS DISTINCT FROM OLD.parsed_at)
     OR (OLD.parser_version IS NOT NULL AND NEW.parser_version IS DISTINCT FROM OLD.parser_version) THEN
    RAISE EXCEPTION 'psc:upload_stage_order';
  END IF;
  -- A terminal failure or rejection records only its own columns; a scan rejection also records
  -- the scan it rejects on (re-review item 2).
  IF NEW.stage IN ('failed', 'rejected') AND (
       NEW.received_at IS DISTINCT FROM OLD.received_at
       OR NEW.received_sha256 IS DISTINCT FROM OLD.received_sha256
       OR NEW.received_size_bytes IS DISTINCT FROM OLD.received_size_bytes
       OR (NOT (NEW.stage = 'rejected' AND NEW.rejection_stage = 'scan')
           AND (NEW.scanned_at IS DISTINCT FROM OLD.scanned_at
                OR NEW.scanner_version IS DISTINCT FROM OLD.scanner_version))
       OR NEW.parsed_at IS DISTINCT FROM OLD.parsed_at
       OR NEW.parser_version IS DISTINCT FROM OLD.parser_version
       OR NEW.accepted_at IS DISTINCT FROM OLD.accepted_at
       OR NEW.dlp_ruleset_version IS DISTINCT FROM OLD.dlp_ruleset_version
       OR NEW.evidence_id IS DISTINCT FROM OLD.evidence_id
       OR (NEW.stage = 'failed' AND (NEW.rejected_at IS NOT NULL OR NEW.rejection_stage IS NOT NULL
           OR NEW.rejection_reason IS NOT NULL OR NEW.original_sha256 IS NOT NULL))
       OR (NEW.stage = 'rejected' AND (NEW.failed_at IS NOT NULL OR NEW.failure_reason IS NOT NULL))) THEN
    RAISE EXCEPTION 'psc:upload_stage_order';
  END IF;
  -- Accepted only together with the evidence version made from this upload (review 1.5b M1d).
  IF NEW.stage = 'accepted' AND NOT EXISTS (SELECT 1 FROM evidence_version v
      WHERE v.tenant_id = NEW.tenant_id AND v.upload_id = NEW.id AND v.evidence_id = NEW.evidence_id) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  -- The display name only disappears, and only on rejection.
  IF NEW.file_name IS DISTINCT FROM OLD.file_name
     AND NOT (NEW.file_name IS NULL AND NEW.stage = 'rejected') THEN
    RAISE EXCEPTION 'psc:upload_identity_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_upload_change BEFORE UPDATE ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION check_evidence_upload_change();

-- Only the current version number changes, and only upwards.
CREATE FUNCTION check_evidence_record_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.id <> OLD.id OR NEW.tenant_id <> OLD.tenant_id OR NEW.assessment_id <> OLD.assessment_id
     OR NEW.created_at <> OLD.created_at THEN
    RAISE EXCEPTION 'psc:evidence_record_immutable';
  END IF;
  IF NEW.current_version_no <= OLD.current_version_no THEN
    RAISE EXCEPTION 'psc:evidence_record_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_record_change BEFORE UPDATE ON evidence_record
  FOR EACH ROW EXECUTE FUNCTION check_evidence_record_change();

-- A record starts at version 1 (re-review item 3).
CREATE FUNCTION check_evidence_record_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.current_version_no <> 1 THEN
    RAISE EXCEPTION 'psc:evidence_record_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_record_insert BEFORE INSERT ON evidence_record
  FOR EACH ROW EXECUTE FUNCTION check_evidence_record_insert();

-- At commit, a record's current version exists (the version is inserted after the record in the
-- same transaction, so the check is deferred).
CREATE FUNCTION check_evidence_record_has_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM evidence_version v WHERE v.tenant_id = NEW.tenant_id
      AND v.evidence_id = NEW.id AND v.version_no = NEW.current_version_no) THEN
    RAISE EXCEPTION 'psc:evidence_record_without_version';
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER evidence_record_has_version AFTER INSERT OR UPDATE ON evidence_record
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_evidence_record_has_version();

-- A version comes only from an upload of the same tenant and assessment that has passed parsing
-- (the same transaction then moves it to accepted), and never points at the quarantine object
-- (review 1.5b M1b, L4).
CREATE FUNCTION check_evidence_version_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_upload evidence_upload%ROWTYPE;
  v_assessment uuid;
BEGIN
  SELECT * INTO v_upload FROM evidence_upload u WHERE u.tenant_id = NEW.tenant_id AND u.id = NEW.upload_id;
  SELECT r.assessment_id INTO v_assessment FROM evidence_record r
    WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.evidence_id;
  -- Versions are numbered without gaps (re-review item 3).
  IF NEW.version_no <> (SELECT coalesce(max(v.version_no), 0) + 1 FROM evidence_version v
                         WHERE v.tenant_id = NEW.tenant_id AND v.evidence_id = NEW.evidence_id) THEN
    RAISE EXCEPTION 'psc:evidence_record_immutable';
  END IF;
  IF v_upload.id IS NULL OR v_upload.stage <> 'parsed'
     OR v_assessment IS DISTINCT FROM v_upload.assessment_id
     OR NEW.object_key = v_upload.object_key THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_version_insert BEFORE INSERT ON evidence_version
  FOR EACH ROW EXECUTE FUNCTION check_evidence_version_insert();

-- A mapping only to the accepted upload's pinned version and requested requirements (M1c).
CREATE FUNCTION check_evidence_mapping_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_upload evidence_upload%ROWTYPE;
BEGIN
  SELECT u.* INTO v_upload FROM evidence_version v
    JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
    WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.evidence_version_id;
  IF v_upload.id IS NULL OR v_upload.stage <> 'accepted'
     OR NEW.version_id <> v_upload.version_id
     OR NOT (NEW.requirement_id = ANY (v_upload.requirement_ids)) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_mapping_insert BEFORE INSERT ON evidence_mapping
  FOR EACH ROW EXECUTE FUNCTION check_evidence_mapping_insert();

CREATE TRIGGER evidence_upload_no_delete BEFORE DELETE ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_record_no_delete BEFORE DELETE ON evidence_record
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_version_append_only BEFORE UPDATE OR DELETE ON evidence_version
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_mapping_append_only BEFORE UPDATE OR DELETE ON evidence_mapping
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- Gate 20: no new upload or mapping on a closed assessment version.
CREATE TRIGGER evidence_upload_closed_version BEFORE INSERT ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER evidence_mapping_closed_version BEFORE INSERT ON evidence_mapping
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();

-- ---------- Cross-tenant tenant lookup for the pipeline ----------
-- The pipeline knows only the upload id. Core binds the returned tenant (no user, no roles) and
-- does everything else under RLS. Returns NULL for an unknown upload or a tenant that is not
-- active (review 1.5b L2); no other column is exposed.
CREATE FUNCTION evidence_upload_tenant(p_upload uuid) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT u.tenant_id FROM evidence_upload u JOIN tenant t ON t.id = u.tenant_id
   WHERE u.id = p_upload AND t.status = 'active'
$$;
REVOKE ALL ON FUNCTION evidence_upload_tenant(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION evidence_upload_tenant(uuid) TO psc_app;

-- ---------- Requirement status lock for Core-sourced writes ----------
-- Row-locks a requirement status in the caller's tenant before Core reads and writes it, so two
-- accepted uploads for the same requirement serialise instead of failing the optimistic write
-- (re-review item 4). psc_app has no UPDATE on requirement_status, so the lock needs a definer.
CREATE FUNCTION lock_requirement_status(p_version uuid, p_requirement text) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_row_version bigint;
BEGIN
  SELECT s.row_version INTO v_row_version FROM requirement_status s
    WHERE s.tenant_id = v_tenant AND s.version_id = p_version AND s.requirement_id = p_requirement
    FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  RETURN v_row_version;
END $$;
REVOKE ALL ON FUNCTION lock_requirement_status(uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION lock_requirement_status(uuid, text) TO psc_app;

-- ---------- Grants ----------
GRANT SELECT ON evidence_upload TO psc_app;
-- Identity columns only: stage results are written by the one-time stage updates (M1a).
GRANT INSERT (id, tenant_id, assessment_id, version_id, requirement_ids, uploaded_by, file_name,
  content_type, size_bytes, object_key, stage) ON evidence_upload TO psc_app;
GRANT UPDATE (stage, file_name, received_at, received_sha256, received_size_bytes, scanned_at,
  scanner_version, parsed_at, parser_version, accepted_at, dlp_ruleset_version, evidence_id,
  rejected_at, rejection_stage, rejection_reason, original_sha256, failed_at, failure_reason)
  ON evidence_upload TO psc_app;
GRANT SELECT, INSERT ON evidence_record TO psc_app;
GRANT UPDATE (current_version_no) ON evidence_record TO psc_app;
GRANT SELECT, INSERT ON evidence_version, evidence_mapping TO psc_app;
