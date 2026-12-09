-- Review 1.3c M6 follow-up (ADR-0034 amendment 2): psc_admin no longer writes the pack tables.
-- Every admin pack write goes through the definer functions below, and each of them needs a write
-- grant for the current transaction:
--   * pack install / withdrawal: admin_begin_pack_write, only for a pending two-person request
--     whose requester and decider may both act as pack operators (admin_pending_request);
--   * single-operator step-up actions (advisory, entitlements, source register; ADR-0034 §5):
--     admin_begin_pack_action, only for an operator who may act as pack operator.
-- A grant is bound to its transaction (id and start time), its kind and (where it has one) its pack
-- and version, so a write can only be the shape the grant allows. One grant per transaction. Every
-- grant writes a platform audit row as the owner, and two-person grants close their request when the
-- action is done, attributed to the grant's decider (security review of this change, M1, L5). Like tenant provisioning (amendment 1 item 7) this
-- cannot prove a human decision against a stolen psc_admin credential; Core re-verifies every pack
-- version's signature before use (ADR-0033 amendment 2), so such a credential cannot bring unsigned
-- content into use. The dev/test role psc_pack_admin (NOLOGIN outside local/test, review M6) keeps
-- its V4 grants.

-- ---------- psc_admin: no direct pack writes ----------
REVOKE INSERT, UPDATE, DELETE ON standard_source, compliance_pack, rules_runtime_version,
  pack_version, pack_artefact, requirement, testing_procedure, rule_version, pack_advisory,
  pack_entitlement FROM psc_admin;
DROP POLICY admin_entitlements ON pack_entitlement;
-- Reads of entitlements across tenants stay possible for the admin listener.
CREATE POLICY admin_read_entitlements ON pack_entitlement FOR SELECT TO psc_admin USING (true);
-- The definer functions run as the owner, which FORCE RLS also binds.
CREATE POLICY owner_entitlements ON pack_entitlement TO psc_owner USING (true) WITH CHECK (true);
REVOKE EXECUTE ON FUNCTION create_advisory_review_tasks(uuid) FROM psc_admin;

-- ---------- Write grants ----------
-- One row per granted admin pack action; readable and writable by the definer functions only.
CREATE TABLE pack_write_grant (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  xact          xid8 NOT NULL,
  kind          text NOT NULL CHECK (kind IN ('pack_install', 'pack_withdraw', 'raiseAdvisory',
                                              'entitlePack', 'revokePackEntitlement',
                                              'syncSourceRegister')),
  request_id    uuid UNIQUE REFERENCES admin_request (id),
  operator_id   uuid NOT NULL REFERENCES platform_operator (id),
  pack_id       text,
  pack_version  text,
  bundle_sha256 text,
  rationale     text CHECK (rationale IS NULL OR length(rationale) <= 2000),
  version_id    uuid,
  granted_at    timestamptz NOT NULL DEFAULT transaction_timestamp(),
  CHECK ((kind IN ('pack_install', 'pack_withdraw')) = (request_id IS NOT NULL)),
  CHECK (kind <> 'pack_install' OR bundle_sha256 IS NOT NULL)
);
-- One grant per transaction (review L2).
CREATE UNIQUE INDEX pack_write_grant_xact ON pack_write_grant (xact);

-- The grant of the current transaction for one of the kinds; raises when there is none.
CREATE FUNCTION pack_current_grant(p_kinds text[])
RETURNS pack_write_grant LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v pack_write_grant%ROWTYPE;
BEGIN
  -- The start time too: transaction ids restart lower in a restored or migrated cluster (review L3).
  SELECT * INTO v FROM pack_write_grant
   WHERE xact = pg_current_xact_id() AND granted_at = transaction_timestamp()
     AND kind = ANY(p_kinds);
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  RETURN v;
END $$;
REVOKE ALL ON FUNCTION pack_current_grant(text[]) FROM PUBLIC;

-- The platform audit row of a grant, written as the owner whatever the caller does (review M1).
CREATE FUNCTION pack_grant_audit(p_grant uuid)
RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  INSERT INTO platform_audit_event (action, outcome, details)
  SELECT 'packWriteGranted', 'success',
         jsonb_strip_nulls(jsonb_build_object(
           'grantId', g.id::text, 'kind', g.kind, 'operator', g.operator_id::text,
           'requestId', g.request_id::text, 'packId', g.pack_id, 'packVersion', g.pack_version,
           'bundleSha256', g.bundle_sha256, 'xact', g.xact::text))
    FROM pack_write_grant g WHERE g.id = p_grant
$$;
REVOKE ALL ON FUNCTION pack_grant_audit(uuid) FROM PUBLIC;

-- One owner-written audit row per tenant- or source-level write under a grant (re-review M1).
CREATE FUNCTION pack_write_audit(p_grant pack_write_grant, p_action text, p_details jsonb)
RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  INSERT INTO platform_audit_event (action, outcome, details)
  VALUES (p_action, 'success',
          p_details || jsonb_build_object('grantId', p_grant.id::text,
                                          'operator', p_grant.operator_id::text))
$$;
REVOKE ALL ON FUNCTION pack_write_audit(pack_write_grant, text, jsonb) FROM PUBLIC;

-- Two-person pack actions: the pending request's payload names the pack, version and (install)
-- digest; the grant takes them from it. The gated write that completes the action closes the
-- request as approved by the grant's decider, with the rationale given here.
CREATE FUNCTION admin_begin_pack_write(p_request uuid, p_kind text, p_operator uuid,
  p_rationale text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_p jsonb;
  v_id uuid := gen_random_uuid();
BEGIN
  IF p_kind IS NULL OR p_kind NOT IN ('pack_install', 'pack_withdraw') THEN
    RAISE EXCEPTION 'psc:invalid_pack_write';
  END IF;
  v_p := admin_pending_request(p_request, p_kind, p_operator, 'pack_operator');
  IF coalesce(v_p ->> 'packId', '') !~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$'
     OR coalesce(v_p ->> 'packVersion', '') !~ '^[0-9A-Za-z.+-]{1,32}$'
     OR (p_kind = 'pack_install' AND coalesce(v_p ->> 'bundleSha256', '') !~ '^[a-f0-9]{64}$') THEN
    RAISE EXCEPTION 'psc:invalid_pack_write';
  END IF;
  INSERT INTO pack_write_grant (id, xact, kind, request_id, operator_id, pack_id, pack_version,
                                bundle_sha256, rationale)
    VALUES (v_id, pg_current_xact_id(), p_kind, p_request, p_operator, v_p ->> 'packId',
            v_p ->> 'packVersion',
            CASE WHEN p_kind = 'pack_install' THEN v_p ->> 'bundleSha256' END, p_rationale);
  PERFORM pack_grant_audit(v_id);
END $$;
REVOKE ALL ON FUNCTION admin_begin_pack_write(uuid, text, uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION admin_begin_pack_write(uuid, text, uuid, text) TO psc_admin;

-- Single-operator step-up actions (ADR-0034 §5).
CREATE FUNCTION admin_begin_pack_action(p_operator uuid, p_action text, p_pack_id text,
  p_pack_version text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_id uuid := gen_random_uuid();
BEGIN
  IF p_action IS NULL OR p_action NOT IN ('raiseAdvisory', 'entitlePack', 'revokePackEntitlement',
                                          'syncSourceRegister')
     OR (p_action = 'syncSourceRegister') <> (p_pack_id IS NULL)
     OR (p_action = 'raiseAdvisory') <> (p_pack_version IS NOT NULL) THEN
    RAISE EXCEPTION 'psc:invalid_pack_write';
  END IF;
  IF NOT admin_operator_may_act(p_operator, 'pack_operator') THEN
    RAISE EXCEPTION 'psc:admin_operator_not_allowed';
  END IF;
  INSERT INTO pack_write_grant (id, xact, kind, operator_id, pack_id, pack_version)
    VALUES (v_id, pg_current_xact_id(), p_action, p_operator, p_pack_id, p_pack_version);
  PERFORM pack_grant_audit(v_id);
END $$;
REVOKE ALL ON FUNCTION admin_begin_pack_action(uuid, text, text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION admin_begin_pack_action(uuid, text, text, text) TO psc_admin;

-- ---------- Gated writes: installation ----------
CREATE FUNCTION admin_pack_ensure_pack(p_pack_id text, p_standard_id text, p_name text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['pack_install']);
BEGIN
  IF p_pack_id IS DISTINCT FROM g.pack_id THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  INSERT INTO compliance_pack (pack_id, standard_id, name) VALUES (p_pack_id, p_standard_id, p_name)
    ON CONFLICT (pack_id) DO NOTHING;
END $$;

CREATE FUNCTION admin_pack_ensure_runtime(p_version text, p_library text, p_fact_schema text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM pack_current_grant(ARRAY['pack_install']);
  INSERT INTO rules_runtime_version (version, library_digest, fact_schema_digest)
    VALUES (p_version, p_library, p_fact_schema) ON CONFLICT (version) DO NOTHING;
END $$;

CREATE FUNCTION admin_pack_supersede(p_pack_id text)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['pack_install']);
  v_count integer;
BEGIN
  IF p_pack_id IS DISTINCT FROM g.pack_id OR g.version_id IS NOT NULL THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  UPDATE pack_version SET state = 'superseded', state_changed_at = now()
   WHERE pack_id = p_pack_id AND state = 'published';
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

-- The one version a grant allows: its pack, version and digest; recorded on the grant. The
-- installer attribution is the request's requester and the grant's decider.
CREATE FUNCTION admin_pack_insert_version(p_id uuid, p_pack_id text, p_pack_version text,
  p_standard_version text, p_sha256 text, p_key_id text, p_signature text, p_manifest jsonb,
  p_platform_api text, p_rules_runtime text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['pack_install']);
  v_installed_by text;
BEGIN
  IF g.version_id IS NOT NULL OR p_pack_id IS DISTINCT FROM g.pack_id
     OR p_pack_version IS DISTINCT FROM g.pack_version
     OR p_sha256 IS DISTINCT FROM g.bundle_sha256 THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  -- Attribution from the request and the grant, not from the caller (review L4).
  SELECT r.requested_by::text || ',' || g.operator_id::text INTO v_installed_by
    FROM admin_request r WHERE r.id = g.request_id;
  INSERT INTO pack_version (id, pack_id, pack_version, state, standard_version, bundle_sha256,
                            signing_key_id, signature, manifest, platform_api_range,
                            rules_runtime_range, installed_by)
    VALUES (p_id, p_pack_id, p_pack_version, 'published', p_standard_version, p_sha256, p_key_id,
            p_signature, p_manifest, p_platform_api, p_rules_runtime, v_installed_by);
  UPDATE pack_write_grant SET version_id = p_id WHERE id = g.id;
  -- The request is closed by the grant's decider (review L5); a later refusal rolls it back.
  PERFORM admin_close_request(g.request_id, g.operator_id, g.rationale,
    jsonb_build_object('packVersionId', p_id::text));
END $$;

-- Content rows only for the version the current grant installed.
CREATE FUNCTION pack_granted_version(p_version uuid)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['pack_install']);
BEGIN
  IF g.version_id IS NULL OR p_version IS DISTINCT FROM g.version_id THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
END $$;
REVOKE ALL ON FUNCTION pack_granted_version(uuid) FROM PUBLIC;

CREATE FUNCTION admin_pack_insert_artefact(p_version uuid, p_path text, p_kind text,
  p_content jsonb)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM pack_granted_version(p_version);
  INSERT INTO pack_artefact (pack_version_id, path, kind, content)
    VALUES (p_version, p_path, p_kind, p_content);
END $$;

CREATE FUNCTION admin_pack_insert_requirement(p_version uuid, p_requirement text, p_parent text,
  p_level integer, p_title text, p_critical boolean, p_assessable boolean, p_ordinal integer)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM pack_granted_version(p_version);
  INSERT INTO requirement (pack_version_id, requirement_id, parent_id, level, short_title,
                           critical, assessable, ordinal)
    VALUES (p_version, p_requirement, p_parent, p_level, p_title, p_critical, p_assessable,
            p_ordinal);
END $$;

CREATE FUNCTION admin_pack_insert_procedure(p_version uuid, p_procedure text, p_requirement text,
  p_types text[])
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM pack_granted_version(p_version);
  INSERT INTO testing_procedure (pack_version_id, procedure_id, requirement_id, procedure_types)
    VALUES (p_version, p_procedure, p_requirement, p_types);
END $$;

CREATE FUNCTION admin_pack_insert_rule(p_version uuid, p_rule text, p_rule_version text,
  p_rule_type text, p_requirements text[], p_runtime_range text, p_definition jsonb)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  PERFORM pack_granted_version(p_version);
  INSERT INTO rule_version (id, pack_version_id, rule_id, rule_version, rule_type, requirement_ids,
                            rules_runtime_range, definition)
    VALUES (gen_random_uuid(), p_version, p_rule, p_rule_version, p_rule_type, p_requirements,
            p_runtime_range, p_definition);
END $$;

-- ---------- Gated writes: lifecycle ----------
-- Withdrawal: advisory -> withdrawn on the granted version only; closes the request.
CREATE FUNCTION admin_pack_withdraw(p_version uuid)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['pack_withdraw']);
  v_count integer;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pack_version v
                  WHERE v.id = p_version AND v.pack_id = g.pack_id
                    AND v.pack_version = g.pack_version) THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  UPDATE pack_version SET state = 'withdrawn', state_changed_at = now()
   WHERE id = p_version AND state = 'advisory';
  GET DIAGNOSTICS v_count = ROW_COUNT;
  IF v_count > 0 THEN
    PERFORM admin_close_request(g.request_id, g.operator_id, g.rationale,
      jsonb_build_object('withdrawn', true));
  END IF;
  RETURN v_count > 0;
END $$;

-- An advisory (FR-PACK-10) as one unit: the version moves to advisory, the advisory row and the
-- review tasks are created together (review L4). Returns the number of tasks, or -1 when the
-- version is in no state an advisory applies to.
CREATE FUNCTION admin_pack_raise_advisory(p_version uuid, p_severity text, p_description text,
  p_affected text[])
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['raiseAdvisory']);
  v_id uuid := gen_random_uuid();
  v_count integer;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pack_version v
                  WHERE v.id = p_version AND v.pack_id = g.pack_id
                    AND v.pack_version = g.pack_version) THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  UPDATE pack_version SET state = 'advisory', state_changed_at = now()
   WHERE id = p_version AND state IN ('published', 'superseded', 'advisory');
  GET DIAGNOSTICS v_count = ROW_COUNT;
  IF v_count = 0 THEN
    RETURN -1;
  END IF;
  INSERT INTO pack_advisory (id, pack_version_id, severity, description, affected_requirement_ids,
                             raised_by)
    VALUES (v_id, p_version, p_severity, p_description, coalesce(p_affected, '{}'),
            g.operator_id::text);
  RETURN create_advisory_review_tasks(v_id);
END $$;

-- ---------- Gated writes: entitlements and the source register ----------
CREATE FUNCTION admin_pack_entitle(p_tenant uuid, p_pack_id text)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['entitlePack']);
  v_count integer;
BEGIN
  IF p_pack_id IS DISTINCT FROM g.pack_id THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  INSERT INTO pack_entitlement (tenant_id, pack_id, granted_by)
    VALUES (p_tenant, p_pack_id, g.operator_id::text) ON CONFLICT (tenant_id, pack_id) DO NOTHING;
  GET DIAGNOSTICS v_count = ROW_COUNT;
  IF v_count > 0 THEN
    PERFORM pack_write_audit(g, 'packEntitlementGranted',
      jsonb_build_object('tenantId', p_tenant::text, 'packId', p_pack_id));
  END IF;
  RETURN v_count;
END $$;

CREATE FUNCTION admin_pack_revoke(p_tenant uuid, p_pack_id text)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['revokePackEntitlement']);
  v_count integer;
BEGIN
  IF p_pack_id IS DISTINCT FROM g.pack_id THEN
    RAISE EXCEPTION 'psc:pack_write_not_granted';
  END IF;
  DELETE FROM pack_entitlement WHERE tenant_id = p_tenant AND pack_id = p_pack_id;
  GET DIAGNOSTICS v_count = ROW_COUNT;
  IF v_count > 0 THEN
    PERFORM pack_write_audit(g, 'packEntitlementRevoked',
      jsonb_build_object('tenantId', p_tenant::text, 'packId', p_pack_id));
  END IF;
  RETURN v_count;
END $$;

CREATE FUNCTION admin_pack_upsert_source(p_id text, p_standard_id text, p_name text,
  p_status text, p_note text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['syncSourceRegister']);
  v_before standard_source%ROWTYPE;
BEGIN
  SELECT * INTO v_before FROM standard_source WHERE register_entry_id = p_id;
  -- Status, standard and name changes are audited (second re-review N1): installation validates
  -- packs against the register.
  IF v_before.register_entry_id IS NULL
     OR ROW(v_before.standard_id, v_before.name, v_before.status)
        IS DISTINCT FROM ROW(p_standard_id, p_name, p_status) THEN
    PERFORM pack_write_audit(g, 'sourceEntryChanged',
      jsonb_strip_nulls(jsonb_build_object(
        'registerEntryId', p_id,
        'from', CASE WHEN v_before.register_entry_id IS NOT NULL THEN
                  jsonb_build_object('standardId', v_before.standard_id, 'name', v_before.name,
                                     'status', v_before.status) END,
        'to', jsonb_build_object('standardId', p_standard_id, 'name', p_name,
                                 'status', p_status))));
  END IF;
  INSERT INTO standard_source (register_entry_id, standard_id, name, status, note)
    VALUES (p_id, p_standard_id, p_name, p_status, p_note)
    ON CONFLICT (register_entry_id) DO UPDATE SET
      standard_id = EXCLUDED.standard_id, name = EXCLUDED.name, status = EXCLUDED.status,
      note = EXCLUDED.note, synced_at = now();
END $$;

CREATE FUNCTION admin_pack_block_missing_sources(p_present text[])
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  g pack_write_grant := pack_current_grant(ARRAY['syncSourceRegister']);
  v_ids text[];
BEGIN
  WITH blocked AS (
    UPDATE standard_source SET status = 'blocked', note = 'removed from the register file',
           synced_at = now()
     WHERE NOT (register_entry_id = ANY(p_present)) AND status <> 'blocked'
    RETURNING register_entry_id)
  SELECT coalesce(array_agg(register_entry_id), '{}') INTO v_ids FROM blocked;
  IF cardinality(v_ids) > 0 THEN
    PERFORM pack_write_audit(g, 'sourceEntriesBlocked',
      jsonb_build_object('blocked', to_jsonb(v_ids)));
  END IF;
  RETURN cardinality(v_ids);
END $$;

DO $$
DECLARE
  f text;
BEGIN
  FOREACH f IN ARRAY ARRAY[
      'admin_pack_ensure_pack(text, text, text)',
      'admin_pack_ensure_runtime(text, text, text)',
      'admin_pack_supersede(text)',
      'admin_pack_insert_version(uuid, text, text, text, text, text, text, jsonb, text, text)',
      'admin_pack_insert_artefact(uuid, text, text, jsonb)',
      'admin_pack_insert_requirement(uuid, text, text, integer, text, boolean, boolean, integer)',
      'admin_pack_insert_procedure(uuid, text, text, text[])',
      'admin_pack_insert_rule(uuid, text, text, text, text[], text, jsonb)',
      'admin_pack_withdraw(uuid)',
      'admin_pack_raise_advisory(uuid, text, text, text[])',
      'admin_pack_entitle(uuid, text)',
      'admin_pack_revoke(uuid, text)',
      'admin_pack_upsert_source(text, text, text, text, text)',
      'admin_pack_block_missing_sources(text[])'] LOOP
    EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
    EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO psc_admin', f);
  END LOOP;
END $$;

-- ---------- Migrations as a separate job ----------
-- Core (psc_app) checks at start-up that the schema is at least the version it was built for;
-- outside local/test it no longer migrates and holds no psc_owner credential.
GRANT SELECT ON flyway_schema_history TO psc_app;
