-- Milestone P1 (FR-ARCH-01 to 03, 05, 06; ADR-0019): the model of a customer's environment. Only adds, so the earlier
-- program runs with it.
--
-- Enforced here, independently of the Java code:
--   * A version and its parts never change and are never deleted; an edit is a new version.
--   * A version is written in one transaction; nothing can be added to it later.
--   * Versions of an environment follow each other without a gap, each naming the one before it.
--   * Every part names who recorded it: the person who saves it, or nobody new if it stayed as it was.
--   * Relations, flows and boundaries only name components of the same version.
--   * A person writes and decides only in their own name; only the newest version is decided, and once.

CREATE TABLE architecture_version (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  environment_id  uuid NOT NULL,
  version_no      integer NOT NULL CHECK (version_no >= 1),
  previous_id     uuid,
  created_by      uuid NOT NULL REFERENCES app_user (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  txid            xid8 NOT NULL DEFAULT pg_current_xact_id(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, environment_id, version_no),
  CHECK ((version_no = 1) = (previous_id IS NULL)),
  FOREIGN KEY (tenant_id, environment_id) REFERENCES environment (tenant_id, id),
  FOREIGN KEY (tenant_id, previous_id) REFERENCES architecture_version (tenant_id, id)
);

CREATE TABLE architecture_component (
  tenant_id          uuid NOT NULL REFERENCES tenant (id),
  architecture_id    uuid NOT NULL,
  element_id         text NOT NULL CHECK (element_id ~ '^[a-z]{1,4}-[0-9]{1,5}$'),
  type               text NOT NULL CHECK (type IN ('business_function', 'payment_function', 'application', 'service',
                       'api', 'database', 'mobile_application', 'sdk', 'cloud_resource', 'network_component', 'hsm',
                       'secure_element', 'cryptographic_component', 'external_system', 'third_party_service_provider',
                       'deployment_environment')),
  name               text NOT NULL CHECK (length(name) BETWEEN 1 AND 128),
  component_version  text CHECK (length(component_version) BETWEEN 1 AND 64),
  facts              jsonb NOT NULL CHECK (jsonb_typeof(facts) = 'array' AND jsonb_array_length(facts) >= 1),
  PRIMARY KEY (tenant_id, architecture_id, element_id),
  FOREIGN KEY (tenant_id, architecture_id) REFERENCES architecture_version (tenant_id, id)
);
-- Scope decisions and facts name components by their name, whatever the capitals.
CREATE UNIQUE INDEX architecture_component_name ON architecture_component (tenant_id, architecture_id, lower(name));

CREATE TABLE architecture_relationship (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  architecture_id  uuid NOT NULL,
  relationship_id  text NOT NULL CHECK (relationship_id ~ '^[a-z]{1,4}-[0-9]{1,5}$'),
  from_id          text NOT NULL,
  to_id            text NOT NULL CHECK (to_id <> from_id),
  type             text NOT NULL CHECK (type IN ('depends_on', 'communicates_with', 'authenticates_to',
                     'cryptographic_dependency', 'security_impacting', 'hosted_on', 'managed_by')),
  facts            jsonb NOT NULL CHECK (jsonb_typeof(facts) = 'array' AND jsonb_array_length(facts) >= 1),
  PRIMARY KEY (tenant_id, architecture_id, relationship_id),
  UNIQUE (tenant_id, architecture_id, from_id, to_id, type),
  FOREIGN KEY (tenant_id, architecture_id) REFERENCES architecture_version (tenant_id, id),
  FOREIGN KEY (tenant_id, architecture_id, from_id)
    REFERENCES architecture_component (tenant_id, architecture_id, element_id),
  FOREIGN KEY (tenant_id, architecture_id, to_id)
    REFERENCES architecture_component (tenant_id, architecture_id, element_id)
);

-- Kinds of data that flow, never the data itself.
CREATE TABLE architecture_flow (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  architecture_id  uuid NOT NULL,
  flow_id          text NOT NULL CHECK (flow_id ~ '^[a-z]{1,4}-[0-9]{1,5}$'),
  kind             text NOT NULL CHECK (kind IN ('payment', 'sensitive')),
  data_types       text[] NOT NULL CHECK (cardinality(data_types) >= 1 AND data_types <@ ARRAY['pan', 'truncated_pan',
                     'sad', 'pin_block', 'cryptographic_key', 'token', 'personal_data', 'credentials', 'other']),
  path             text[] NOT NULL CHECK (cardinality(path) BETWEEN 2 AND 50),
  facts            jsonb NOT NULL CHECK (jsonb_typeof(facts) = 'array' AND jsonb_array_length(facts) >= 1),
  PRIMARY KEY (tenant_id, architecture_id, flow_id),
  FOREIGN KEY (tenant_id, architecture_id) REFERENCES architecture_version (tenant_id, id)
);

CREATE TABLE architecture_boundary (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  architecture_id  uuid NOT NULL,
  boundary_id      text NOT NULL CHECK (boundary_id ~ '^[a-z]{1,4}-[0-9]{1,5}$'),
  name             text NOT NULL CHECK (length(name) BETWEEN 1 AND 128),
  members          text[] NOT NULL,
  facts            jsonb NOT NULL CHECK (jsonb_typeof(facts) = 'array' AND jsonb_array_length(facts) >= 1),
  PRIMARY KEY (tenant_id, architecture_id, boundary_id),
  FOREIGN KEY (tenant_id, architecture_id) REFERENCES architecture_version (tenant_id, id)
);

-- The customer's word on a version (FR-ARCH-05). A confirmed version is the environment profile.
CREATE TABLE architecture_decision (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  architecture_id  uuid NOT NULL,
  decision         text NOT NULL CHECK (decision IN ('confirm', 'reject')),
  corrections      text CHECK (length(corrections) BETWEEN 1 AND 8000),
  decided_by       uuid NOT NULL REFERENCES app_user (id),
  decided_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, architecture_id),
  CHECK (decision = 'confirm' OR corrections IS NOT NULL),
  FOREIGN KEY (tenant_id, architecture_id) REFERENCES architecture_version (tenant_id, id)
);

CREATE FUNCTION check_architecture_version_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  -- One after the other with decisions, so that no version is confirmed while a newer one is saved.
  PERFORM pg_advisory_xact_lock(hashtextextended('architecture:' || NEW.environment_id, 0));
  IF NEW.previous_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM architecture_version p
      WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.previous_id
        AND p.environment_id = NEW.environment_id AND p.version_no = NEW.version_no - 1) THEN
    RAISE EXCEPTION 'psc:architecture_previous';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER architecture_version_insert BEFORE INSERT ON architecture_version
  FOR EACH ROW EXECUTE FUNCTION check_architecture_version_insert();

-- The program cannot set txid or created_at.
CREATE FUNCTION check_architecture_part_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  named text[];
  v_previous uuid;
  v_same boolean;
BEGIN
  SELECT v.previous_id INTO v_previous FROM architecture_version v WHERE v.tenant_id = NEW.tenant_id
    AND v.id = NEW.architecture_id AND v.txid = pg_current_xact_id() AND v.created_at = transaction_timestamp();
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:architecture_complete';
  END IF;
  -- Nobody can be named as the source of what somebody else records.
  IF NEW.facts IS DISTINCT FROM jsonb_build_array(jsonb_build_object('key', 'recorded', 'value', true,
      'label', 'customer_declaration', 'sources', jsonb_build_array(jsonb_build_object(
        'kind', 'customer_confirmation', 'ref', current_setting('app.user_id', true))))) THEN
    EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I p WHERE p.tenant_id = $1 AND p.architecture_id = $2
      AND to_jsonb(p) - ''architecture_id'' = $3)', TG_TABLE_NAME)
      INTO v_same USING NEW.tenant_id, v_previous, to_jsonb(NEW) - 'architecture_id';
    IF NOT v_same THEN
      RAISE EXCEPTION 'psc:architecture_source';
    END IF;
  END IF;
  IF TG_TABLE_NAME = 'architecture_flow' THEN
    named := NEW.path;
  ELSIF TG_TABLE_NAME = 'architecture_boundary' THEN
    named := NEW.members;
  END IF;
  IF EXISTS (SELECT 1 FROM unnest(named) AS n(element) WHERE n.element IS NULL OR NOT EXISTS (
      SELECT 1 FROM architecture_component c WHERE c.tenant_id = NEW.tenant_id
        AND c.architecture_id = NEW.architecture_id AND c.element_id = n.element)) THEN
    RAISE EXCEPTION 'psc:architecture_unknown_element';
  END IF;
  RETURN NEW;
END $$;

CREATE FUNCTION check_architecture_decision_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE v_version architecture_version%ROWTYPE;
BEGIN
  IF NEW.decided_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  SELECT * INTO v_version FROM architecture_version WHERE tenant_id = NEW.tenant_id AND id = NEW.architecture_id;
  PERFORM pg_advisory_xact_lock(hashtextextended('architecture:' || v_version.environment_id, 0));
  IF EXISTS (SELECT 1 FROM architecture_version v WHERE v.tenant_id = NEW.tenant_id
      AND v.environment_id = v_version.environment_id AND v.version_no > v_version.version_no) THEN
    RAISE EXCEPTION 'psc:architecture_newer';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER architecture_decision_insert BEFORE INSERT ON architecture_decision
  FOR EACH ROW EXECUTE FUNCTION check_architecture_decision_insert();

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['architecture_component', 'architecture_relationship', 'architecture_flow',
      'architecture_boundary'] LOOP
    EXECUTE format('CREATE TRIGGER %I BEFORE INSERT ON %I
      FOR EACH ROW EXECUTE FUNCTION check_architecture_part_insert()', t || '_insert', t);
  END LOOP;
  FOREACH t IN ARRAY ARRAY['architecture_version', 'architecture_component', 'architecture_relationship',
      'architecture_flow', 'architecture_boundary', 'architecture_decision'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
    EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change()', t || '_append_only', t);
    EXECUTE format('GRANT SELECT ON %I TO psc_app', t);
  END LOOP;
END $$;

GRANT INSERT (id, tenant_id, environment_id, version_no, previous_id, created_by) ON architecture_version TO psc_app;
GRANT INSERT ON architecture_component, architecture_relationship, architecture_flow, architecture_boundary TO psc_app;
GRANT INSERT (tenant_id, architecture_id, decision, corrections, decided_by) ON architecture_decision TO psc_app;
