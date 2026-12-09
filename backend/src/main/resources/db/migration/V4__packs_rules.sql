-- Increment 1.4: pack registry and rules runtime (ADR-0033, ADR-0007 amendment 1).
-- Pack data is platform-wide (no tenant column): readable by psc_app, writable only by the
-- psc_pack_admin operator role. Entitlements and rule evaluations are tenant data (FORCE RLS).

CREATE TABLE standard_source (
  register_entry_id  text PRIMARY KEY CHECK (length(register_entry_id) <= 128),
  standard_id        text NOT NULL CHECK (length(standard_id) <= 128),
  name               text NOT NULL CHECK (length(name) <= 200),
  status             text NOT NULL CHECK (status IN ('available', 'blocked', 'out_of_scope', 'to_verify')),
  note               text CHECK (note IS NULL OR length(note) <= 500),
  synced_at          timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE compliance_pack (
  pack_id      text PRIMARY KEY CHECK (pack_id ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$'),
  standard_id  text NOT NULL,
  name         text NOT NULL CHECK (length(name) <= 500),
  created_at   timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE rules_runtime_version (
  version             text PRIMARY KEY CHECK (length(version) <= 32),
  library_digest      text NOT NULL CHECK (library_digest ~ '^[a-f0-9]{64}$'),
  fact_schema_digest  text NOT NULL CHECK (fact_schema_digest ~ '^[a-f0-9]{64}$'),
  registered_at       timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE pack_version (
  id                    uuid PRIMARY KEY,
  pack_id               text NOT NULL REFERENCES compliance_pack (pack_id),
  pack_version          text NOT NULL CHECK (length(pack_version) <= 32),
  state                 text NOT NULL CHECK (state IN ('published', 'advisory', 'superseded', 'withdrawn')),
  standard_version      text NOT NULL,
  bundle_sha256         text NOT NULL UNIQUE CHECK (bundle_sha256 ~ '^[a-f0-9]{64}$'),
  signing_key_id        text NOT NULL,
  signature             text NOT NULL,
  manifest              jsonb NOT NULL,
  platform_api_range    text NOT NULL,
  rules_runtime_range   text NOT NULL,
  installed_by          text NOT NULL CHECK (length(installed_by) <= 128),
  installed_at          timestamptz NOT NULL DEFAULT now(),
  state_changed_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (pack_id, pack_version)
);
CREATE UNIQUE INDEX pack_version_one_published ON pack_version (pack_id) WHERE state = 'published';

-- Every pack file, verbatim (catalogue, rules, evidence/test definitions, status mapping, UI,
-- reports, workflow extensions): generic storage, no pack-specific columns (FR-PACK-08).
CREATE TABLE pack_artefact (
  pack_version_id  uuid NOT NULL REFERENCES pack_version (id),
  path             text NOT NULL CHECK (length(path) BETWEEN 1 AND 512),
  kind             text NOT NULL,
  content          jsonb NOT NULL,
  PRIMARY KEY (pack_version_id, path)
);

-- Deterministic enumeration source (FR-COV-01): one row per catalogue requirement.
CREATE TABLE requirement (
  pack_version_id  uuid NOT NULL REFERENCES pack_version (id),
  requirement_id   text NOT NULL,
  parent_id        text,
  level            integer NOT NULL,
  short_title      text NOT NULL,
  critical         boolean NOT NULL,
  assessable       boolean NOT NULL,
  ordinal          integer NOT NULL,
  PRIMARY KEY (pack_version_id, requirement_id)
);

CREATE TABLE testing_procedure (
  pack_version_id  uuid NOT NULL,
  procedure_id     text NOT NULL,
  requirement_id   text NOT NULL,
  procedure_types  text[] NOT NULL,
  PRIMARY KEY (pack_version_id, procedure_id),
  FOREIGN KEY (pack_version_id, requirement_id) REFERENCES requirement (pack_version_id, requirement_id)
);

CREATE TABLE rule_version (
  id                   uuid PRIMARY KEY,
  pack_version_id      uuid NOT NULL REFERENCES pack_version (id),
  rule_id              text NOT NULL,
  rule_version         text NOT NULL,
  rule_type            text NOT NULL,
  requirement_ids      text[] NOT NULL,
  rules_runtime_range  text NOT NULL,
  definition           jsonb NOT NULL,
  UNIQUE (pack_version_id, rule_id)
);

CREATE TABLE pack_advisory (
  id                         uuid PRIMARY KEY,
  pack_version_id            uuid NOT NULL REFERENCES pack_version (id),
  severity                   text NOT NULL CHECK (severity IN ('low', 'medium', 'high', 'critical')),
  description                text NOT NULL CHECK (length(description) BETWEEN 1 AND 4000),
  affected_requirement_ids   text[] NOT NULL DEFAULT '{}',
  raised_by                  text NOT NULL,
  raised_at                  timestamptz NOT NULL DEFAULT now()
);

-- Pack versions are immutable except for their lifecycle state.
CREATE FUNCTION reject_pack_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'pack content is immutable';
END $$;
CREATE TRIGGER pack_version_immutable BEFORE UPDATE OF id, pack_id, pack_version, standard_version,
  bundle_sha256, signing_key_id, signature, manifest, platform_api_range, rules_runtime_range,
  installed_by, installed_at ON pack_version FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
CREATE TRIGGER pack_artefact_immutable BEFORE UPDATE OR DELETE ON pack_artefact
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
CREATE TRIGGER rule_version_immutable BEFORE UPDATE OR DELETE ON rule_version
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
CREATE TRIGGER requirement_immutable BEFORE UPDATE OR DELETE ON requirement
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
CREATE TRIGGER pack_advisory_append_only BEFORE UPDATE OR DELETE ON pack_advisory
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
CREATE TRIGGER testing_procedure_immutable BEFORE UPDATE OR DELETE ON testing_procedure
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();

-- Lifecycle enforced in the database too (review 1.4 M4): only these state changes are allowed,
-- and nothing ever leaves "withdrawn" (withdrawn versions can never be pinned again).
CREATE FUNCTION check_pack_state_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.state IS DISTINCT FROM OLD.state AND NOT (
       (OLD.state = 'published'  AND NEW.state IN ('superseded', 'advisory'))
    OR (OLD.state = 'superseded' AND NEW.state = 'advisory')
    OR (OLD.state = 'advisory'   AND NEW.state = 'withdrawn')) THEN
    RAISE EXCEPTION 'pack state change % -> % is not allowed', OLD.state, NEW.state;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER pack_version_state_lifecycle BEFORE UPDATE OF state ON pack_version
  FOR EACH ROW EXECUTE FUNCTION check_pack_state_change();

-- ---------- Tenant tables ----------
CREATE TABLE pack_entitlement (
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  pack_id     text NOT NULL REFERENCES compliance_pack (pack_id),
  granted_by  text NOT NULL,
  granted_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, pack_id)
);
ALTER TABLE pack_entitlement ENABLE ROW LEVEL SECURITY;
ALTER TABLE pack_entitlement FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON pack_entitlement
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
-- The platform operator grants entitlements for any tenant (operator command only).
CREATE POLICY operator_entitlements ON pack_entitlement TO psc_pack_admin USING (true) WITH CHECK (true);

-- Rule evaluations (FR-RULE-05): rule version, runtime version, input digest, result.
CREATE TABLE rule_evaluation (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  rule_version_id  uuid NOT NULL REFERENCES rule_version (id),
  runtime_version  text NOT NULL REFERENCES rules_runtime_version (version),
  inputs_sha256    text NOT NULL CHECK (inputs_sha256 ~ '^[a-f0-9]{64}$'),
  status           text NOT NULL CHECK (status IN ('evaluated', 'skipped', 'not_evaluable')),
  outcome          text,
  reason           text,
  evaluated_at     timestamptz NOT NULL DEFAULT now(),
  CHECK ((status = 'evaluated') = (outcome IS NOT NULL))
);
CREATE INDEX rule_evaluation_tenant ON rule_evaluation (tenant_id, evaluated_at DESC);
ALTER TABLE rule_evaluation ENABLE ROW LEVEL SECURITY;
ALTER TABLE rule_evaluation FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON rule_evaluation
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE TRIGGER rule_evaluation_insert_only BEFORE UPDATE OR DELETE ON rule_evaluation
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();

-- ---------- Grants ----------
GRANT SELECT ON standard_source, compliance_pack, rules_runtime_version, pack_version, pack_artefact,
  requirement, testing_procedure, rule_version, pack_advisory TO psc_app;
GRANT SELECT ON pack_entitlement TO psc_app;
GRANT SELECT, INSERT ON rule_evaluation TO psc_app;

GRANT SELECT, INSERT, UPDATE ON standard_source TO psc_pack_admin;
GRANT SELECT, INSERT ON compliance_pack, rules_runtime_version, pack_artefact, requirement,
  testing_procedure, rule_version, pack_advisory TO psc_pack_admin;
GRANT SELECT, INSERT ON pack_version TO psc_pack_admin;
GRANT UPDATE (state, state_changed_at) ON pack_version TO psc_pack_admin;
GRANT SELECT, INSERT, DELETE ON pack_entitlement TO psc_pack_admin;
-- The operator role neither reads tenant data nor writes arbitrary audit rows (review 1.4 L11).
CREATE FUNCTION pack_operator_tenant_exists(p_tenant uuid) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM tenant WHERE id = p_tenant)
$$;
REVOKE ALL ON FUNCTION pack_operator_tenant_exists(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION pack_operator_tenant_exists(uuid) TO psc_pack_admin;

CREATE FUNCTION record_pack_operator_audit(p_action text, p_outcome text, p_details jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF p_action NOT IN ('installPack', 'raiseAdvisory', 'withdrawPack', 'entitlePack',
                      'revokePackEntitlement', 'syncSourceRegister') THEN
    RAISE EXCEPTION 'not a pack operator action';
  END IF;
  INSERT INTO platform_audit_event (action, outcome, details) VALUES (p_action, p_outcome, p_details);
END $$;
REVOKE ALL ON FUNCTION record_pack_operator_audit(text, text, jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION record_pack_operator_audit(text, text, jsonb) TO psc_pack_admin;
