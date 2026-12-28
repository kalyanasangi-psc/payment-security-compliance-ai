-- Evidence provenance completeness check (release gate 7, first half: "100% of evidence versions
-- with complete mandatory provenance"; FR-PROV-01/03).
--
-- Roles (created by IaC; locally by db/init/00-roles.sql) before this migration runs:
--   * psc_provenance_reader: NOLOGIN, no elevated attribute. Owns evidence_provenance_facts and
--     holds column-level SELECT on the evidence metadata it reads, under SELECT-only RLS policies
--     of its own. It cannot read object keys, file names or any other column. psc_owner is a
--     member WITH INHERIT FALSE, SET TRUE only so that this migration can hand the function over:
--     without inheritance the reader's policies and column grants never apply to psc_owner or its
--     definers.
--   * psc_provenance_verifier: LOGIN, the verifier command (ProvenanceVerifierMain). It may only
--     execute evidence_provenance_facts; it holds no table privilege.
-- ADR-0017's psc_audit and psc_audit_verifier are unchanged (no owner policy or definer for them).
--
-- evidence_provenance_facts returns, per evidence version, identifiers, metadata columns, the
-- linked upload's pipeline columns, a mapping count and an allow-listed copy of the provenance
-- object: only the keys the check reads (no file name, DLP categories or redaction count). A field
-- of the wrong JSON type is replaced by the marker "malformed:<type>", so its value never leaves.
-- Keyset pagination on the primary key, at most 1000 rows a call.
--
-- Rollback (forward-only; a later migration would): DROP FUNCTION evidence_provenance_facts(uuid,
-- integer); DROP the reader policies and REVOKE its column grants. No data changes.

-- Fails closed when the roles are not as required (review of V24, N1): an inheriting membership
-- would let every psc_owner definer read all tenants' evidence rows through the reader's policies.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'psc_provenance_reader'
                 AND NOT rolcanlogin AND NOT rolsuper AND NOT rolbypassrls)
     OR NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'psc_provenance_verifier'
                    AND NOT rolsuper AND NOT rolbypassrls)
     OR EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles g ON g.oid = m.roleid
                WHERE g.rolname = 'psc_provenance_reader' AND m.inherit_option)
     OR EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles g ON g.oid = m.roleid
                JOIN pg_roles r ON r.oid = m.member
                WHERE g.rolname = 'psc_provenance_reader' AND r.rolname <> 'psc_owner'
                -- On AWS psc_master creates the roles and so may hand them out (PostgreSQL 16+); it
                -- is not the reader now, but could make itself so (ADR-0024 rev 6). Changed 2026-12-28,
                -- before any run on AWS.
                AND NOT (r.rolname = 'psc_master' AND NOT m.set_option)) THEN
    RAISE EXCEPTION 'psc:provenance_roles_not_as_required';
  END IF;
END $$;

GRANT SELECT (id, tenant_id, evidence_id, version_no, upload_id, integrity_sha256,
  classification, trust_level, collection_method, collected_by, provenance)
  ON evidence_version TO psc_provenance_reader;
GRANT SELECT (id, tenant_id, stage, evidence_id, received_sha256, scanner_version,
  parser_version, dlp_ruleset_version) ON evidence_upload TO psc_provenance_reader;
GRANT SELECT (tenant_id, evidence_version_id) ON evidence_mapping TO psc_provenance_reader;
CREATE POLICY provenance_reader ON evidence_version FOR SELECT TO psc_provenance_reader
  USING (true);
CREATE POLICY provenance_reader ON evidence_upload FOR SELECT TO psc_provenance_reader
  USING (true);
CREATE POLICY provenance_reader ON evidence_mapping FOR SELECT TO psc_provenance_reader
  USING (true);

-- A JSON value kept only when it has the expected type; otherwise a type marker.
CREATE FUNCTION provenance_typed(p_value jsonb, p_type text)
RETURNS jsonb LANGUAGE sql IMMUTABLE SET search_path = psc, pg_temp AS $$
  SELECT CASE
    WHEN p_value IS NULL OR jsonb_typeof(p_value) = 'null' THEN NULL
    WHEN jsonb_typeof(p_value) = p_type THEN p_value
    ELSE to_jsonb('malformed:' || jsonb_typeof(p_value))
  END
$$;
REVOKE ALL ON FUNCTION provenance_typed(jsonb, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION provenance_typed(jsonb, text) TO psc_provenance_reader;

CREATE FUNCTION evidence_provenance_facts(p_after_id uuid, p_limit integer)
RETURNS TABLE (version_id uuid, tenant_id uuid, evidence_id uuid, version_no integer,
  integrity_sha256 text, classification text, trust_level text, collection_method text,
  collected_by uuid, provenance jsonb, upload_id uuid, upload_same_tenant boolean,
  upload_stage text, upload_evidence_id uuid, upload_received_sha256 text,
  upload_scanner_version text, upload_parser_version text, upload_dlp_ruleset_version text,
  mappings bigint)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT v.id, v.tenant_id, v.evidence_id, v.version_no, v.integrity_sha256, v.classification,
    v.trust_level, v.collection_method, v.collected_by,
    jsonb_strip_nulls(jsonb_build_object(
      'sourceSystem', provenance_typed(v.provenance -> 'sourceSystem', 'string'),
      'collectionMethod', provenance_typed(v.provenance -> 'collectionMethod', 'string'),
      'collector', CASE WHEN jsonb_typeof(v.provenance -> 'collector') = 'object'
        THEN jsonb_strip_nulls(jsonb_build_object(
          'identity', provenance_typed(v.provenance #> '{collector,identity}', 'string'),
          'version', provenance_typed(v.provenance #> '{collector,version}', 'string'),
          'principalId', provenance_typed(v.provenance #> '{collector,principalId}', 'string')))
        ELSE provenance_typed(v.provenance -> 'collector', 'object') END,
      'collectedAt', provenance_typed(v.provenance -> 'collectedAt', 'string'),
      'integrityHash', provenance_typed(v.provenance -> 'integrityHash', 'string'),
      'classification', provenance_typed(v.provenance -> 'classification', 'string'),
      'trustLevel', provenance_typed(v.provenance -> 'trustLevel', 'string'),
      'pipeline', CASE WHEN jsonb_typeof(v.provenance -> 'pipeline') = 'object'
        THEN jsonb_strip_nulls(jsonb_build_object(
          'malwareScan', provenance_typed(v.provenance #> '{pipeline,malwareScan}', 'string'),
          'scannerVersion', provenance_typed(v.provenance #> '{pipeline,scannerVersion}', 'string'),
          'parserVersion', provenance_typed(v.provenance #> '{pipeline,parserVersion}', 'string'),
          'uploadId', provenance_typed(v.provenance #> '{pipeline,uploadId}', 'string'),
          'originalSha256', provenance_typed(v.provenance #> '{pipeline,originalSha256}', 'string'),
          'intermediateSha256',
            provenance_typed(v.provenance #> '{pipeline,intermediateSha256}', 'string'),
          'dlp', CASE WHEN jsonb_typeof(v.provenance #> '{pipeline,dlp}') = 'object'
            THEN jsonb_strip_nulls(jsonb_build_object(
              'recogniserVersion',
                provenance_typed(v.provenance #> '{pipeline,dlp,recogniserVersion}', 'string'),
              'outcome', provenance_typed(v.provenance #> '{pipeline,dlp,outcome}', 'string')))
            ELSE provenance_typed(v.provenance #> '{pipeline,dlp}', 'object') END))
        ELSE provenance_typed(v.provenance -> 'pipeline', 'object') END,
      'transformations', CASE WHEN jsonb_typeof(v.provenance -> 'transformations') = 'array'
        THEN coalesce((SELECT jsonb_agg(CASE WHEN jsonb_typeof(t) = 'object'
            THEN jsonb_strip_nulls(jsonb_build_object(
              'step', provenance_typed(t -> 'step', 'string'),
              'tool', provenance_typed(t -> 'tool', 'string'),
              'version', provenance_typed(t -> 'version', 'string'),
              'at', provenance_typed(t -> 'at', 'string')))
            ELSE to_jsonb('malformed:' || jsonb_typeof(t)) END ORDER BY n)
          FROM jsonb_array_elements(v.provenance -> 'transformations') WITH ORDINALITY AS e(t, n)),
          '[]'::jsonb)
        ELSE provenance_typed(v.provenance -> 'transformations', 'array') END)),
    v.upload_id, u.tenant_id = v.tenant_id, u.stage, u.evidence_id, u.received_sha256,
    u.scanner_version, u.parser_version, u.dlp_ruleset_version,
    (SELECT count(*) FROM evidence_mapping m
      WHERE m.tenant_id = v.tenant_id AND m.evidence_version_id = v.id)
  FROM evidence_version v
  LEFT JOIN evidence_upload u ON u.id = v.upload_id
  WHERE v.id > coalesce(p_after_id, '00000000-0000-0000-0000-000000000000'::uuid)
  ORDER BY v.id
  LIMIT least(greatest(coalesce(p_limit, 1000), 1), 1000)
$$;

-- Privileges first, while psc_owner still owns the function (a later REVOKE by a non-owner is a
-- silent no-op); the hand-over keeps them. The new owner needs CREATE on the schema for the
-- hand-over only; ownership stays after the revoke.
REVOKE ALL ON FUNCTION evidence_provenance_facts(uuid, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION evidence_provenance_facts(uuid, integer) TO psc_provenance_verifier;
GRANT CREATE ON SCHEMA psc TO psc_provenance_reader;
ALTER FUNCTION evidence_provenance_facts(uuid, integer) OWNER TO psc_provenance_reader;
REVOKE CREATE ON SCHEMA psc FROM psc_provenance_reader;
