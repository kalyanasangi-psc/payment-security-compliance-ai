-- Increment 1.2: tenancy, identity, memberships, audit (ADR-0008, ADR-0009, ADR-0017, DATA_MODEL §2).
-- Runs as psc_owner. psc_app is the runtime role: not owner, NOBYPASSRLS.

-- ---------- Platform tables (no tenant RLS; access limited by grants) ----------
CREATE TABLE tenant (
  id          uuid PRIMARY KEY,
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  geography   text NOT NULL CHECK (length(geography) BETWEEN 1 AND 32),
  status      text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'suspended', 'offboarding')),
  created_at  timestamptz NOT NULL DEFAULT now()
);

-- One row per federated identity provider; maps the IdP to exactly one tenant (ADR-0009).
CREATE TABLE identity_provider (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  issuer      text NOT NULL,
  idp_key     text NOT NULL DEFAULT '',
  created_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (issuer, idp_key)
);

-- Users are keyed by (identity provider, subject): the same email from two IdPs is two users.
CREATE TABLE app_user (
  id                    uuid PRIMARY KEY,
  identity_provider_id  uuid NOT NULL REFERENCES identity_provider (id),
  subject               text NOT NULL CHECK (length(subject) BETWEEN 1 AND 255),
  email                 text CHECK (email IS NULL OR length(email) <= 254),
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (identity_provider_id, subject)
);

-- Platform-level audit for events with no tenant (e.g. sign-in from an unknown IdP).
CREATE TABLE platform_audit_event (
  seq             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  occurred_at     timestamptz NOT NULL DEFAULT now(),
  action          text NOT NULL,
  outcome         text NOT NULL CHECK (outcome IN ('success', 'denied', 'failure')),
  correlation_id  text,
  details         jsonb NOT NULL DEFAULT '{}'::jsonb
);

-- ---------- Tenant tables (FORCE RLS, fail closed) ----------
CREATE TABLE membership (
  id            uuid PRIMARY KEY,
  tenant_id     uuid NOT NULL REFERENCES tenant (id),
  user_id       uuid NOT NULL REFERENCES app_user (id),
  kind          text NOT NULL CHECK (kind IN ('member', 'external_assessor', 'lab', 'partner', 'support')),
  roles         text[] NOT NULL CHECK (cardinality(roles) BETWEEN 1 AND 12),
  -- Explicit ABAC scope (fails closed): {"type":"tenant"} or {"type":"products","productIds":[...]}
  -- with at least one product. Anything else is rejected.
  -- coalesce: a CHECK passes on NULL, so missing keys must evaluate to false, not NULL.
  scope         jsonb NOT NULL DEFAULT '{"type":"tenant"}'::jsonb CHECK (coalesce(
                  scope = '{"type":"tenant"}'::jsonb
                  OR (scope ->> 'type' = 'products'
                      AND jsonb_typeof(scope -> 'productIds') = 'array'
                      AND jsonb_array_length(scope -> 'productIds') BETWEEN 1 AND 500
                      AND (scope - 'type' - 'productIds') = '{}'::jsonb), false)),
  is_home       boolean NOT NULL DEFAULT false,
  valid_from    timestamptz NOT NULL DEFAULT now(),
  valid_to      timestamptz,
  granted_by    uuid,
  created_at    timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, user_id)
);

CREATE TABLE invitation (
  id                    uuid PRIMARY KEY,
  tenant_id             uuid NOT NULL REFERENCES tenant (id),
  identity_provider_id  uuid NOT NULL REFERENCES identity_provider (id),
  email                 text NOT NULL CHECK (email = lower(email) AND length(email) <= 254),
  kind                  text NOT NULL CHECK (kind IN ('member', 'external_assessor', 'lab', 'partner')),
  roles                 text[] NOT NULL CHECK (cardinality(roles) BETWEEN 1 AND 12),
  expires_at            timestamptz NOT NULL,
  accepted_at           timestamptz,
  created_by            uuid,
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id)
);

CREATE TABLE organization (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  created_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, name)
);

CREATE TABLE product (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL,
  organization_id  uuid NOT NULL,
  name             text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  created_at       timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, organization_id, name),
  FOREIGN KEY (tenant_id, organization_id) REFERENCES organization (tenant_id, id)
);

CREATE TABLE environment (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL,
  product_id  uuid NOT NULL,
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  kind        text NOT NULL CHECK (kind IN ('production', 'staging', 'test', 'development')),
  created_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, product_id, name),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id)
);

CREATE TABLE idempotency_key (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  principal_id     uuid NOT NULL,
  route            text NOT NULL,
  idem_key         uuid NOT NULL,
  request_hash     text NOT NULL,
  response_status  integer NOT NULL,
  response_body    jsonb,
  created_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, principal_id, route, idem_key)
);

CREATE TABLE audit_event (
  seq             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  occurred_at     timestamptz NOT NULL DEFAULT now(),
  actor_user_id   uuid,
  action          text NOT NULL,
  outcome         text NOT NULL CHECK (outcome IN ('success', 'denied', 'failure')),
  subject_type    text,
  subject_id      text,
  correlation_id  text,
  details         jsonb NOT NULL DEFAULT '{}'::jsonb
);
CREATE INDEX audit_event_tenant_seq ON audit_event (tenant_id, seq DESC);

-- Row-level security: tenant context comes only from Core (SET LOCAL via set_config).
-- An unset or empty app.tenant_id yields NULL, which matches no rows (fail closed).
DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['membership','invitation','organization','product','environment','idempotency_key','audit_event'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;

-- app_user has no tenant column. The runtime role sees only: itself (app.user_id), members of the
-- active tenant (membership is itself tenant-filtered), and users of the active tenant's IdPs
-- (needed at sign-in). New users may only be created for an IdP of the active tenant.
ALTER TABLE app_user ENABLE ROW LEVEL SECURITY;
ALTER TABLE app_user FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_scoped_users ON app_user
  USING (
    id = nullif(current_setting('app.user_id', true), '')::uuid
    OR EXISTS (SELECT 1 FROM membership m WHERE m.user_id = app_user.id)
    OR identity_provider_id IN (
      SELECT i.id FROM identity_provider i
      WHERE i.tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid))
  WITH CHECK (
    identity_provider_id IN (
      SELECT i.id FROM identity_provider i
      WHERE i.tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid));
CREATE POLICY owner_read_users ON app_user FOR SELECT TO psc_owner USING (true);

-- M2: a user has at most one home membership, and only in the tenant of the user's own IdP.
CREATE UNIQUE INDEX membership_one_home ON membership (user_id) WHERE is_home;
CREATE FUNCTION check_home_membership() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.is_home AND NOT EXISTS (
      SELECT 1 FROM app_user u JOIN identity_provider i ON i.id = u.identity_provider_id
      WHERE u.id = NEW.user_id AND i.tenant_id = NEW.tenant_id) THEN
    RAISE EXCEPTION 'home membership must be in the tenant of the user''s identity provider';
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION check_home_membership() FROM PUBLIC;
CREATE TRIGGER membership_home_check BEFORE INSERT OR UPDATE OF is_home, tenant_id, user_id
  ON membership FOR EACH ROW EXECUTE FUNCTION check_home_membership();

-- Audit records are insert-only for every role (ADR-0017).
CREATE FUNCTION reject_audit_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'audit records are insert-only';
END $$;
CREATE TRIGGER audit_event_insert_only BEFORE UPDATE OR DELETE ON audit_event
  FOR EACH ROW EXECUTE FUNCTION reject_audit_change();
CREATE TRIGGER platform_audit_event_insert_only BEFORE UPDATE OR DELETE ON platform_audit_event
  FOR EACH ROW EXECUTE FUNCTION reject_audit_change();
CREATE TRIGGER audit_event_no_truncate BEFORE TRUNCATE ON audit_event
  FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();
CREATE TRIGGER platform_audit_event_no_truncate BEFORE TRUNCATE ON platform_audit_event
  FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();

-- Cross-tenant read of the signed-in user's own memberships only. The user comes from the
-- transaction setting app.user_id (set by Core from the session), never from a parameter, so an
-- injected or buggy call cannot read another user's memberships. "home" is recomputed from the
-- user's IdP tenant rather than trusted from the flag.
CREATE FUNCTION user_memberships()
RETURNS TABLE (membership_id uuid, tenant_id uuid, tenant_name text, kind text, roles text[], is_home boolean, valid_to timestamptz)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT m.id, m.tenant_id, t.name, m.kind, m.roles,
         (m.is_home AND i.tenant_id = m.tenant_id), m.valid_to
  FROM membership m
  JOIN tenant t ON t.id = m.tenant_id
  JOIN app_user u ON u.id = m.user_id
  JOIN identity_provider i ON i.id = u.identity_provider_id
  WHERE m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
    AND t.status = 'active'
    AND m.valid_from <= now()
    AND (m.valid_to IS NULL OR m.valid_to > now())
  ORDER BY 6 DESC, t.name
$$;
-- The definer function runs as psc_owner and must see this user's memberships in every tenant.
-- FORCE RLS applies to the owner too, so the owner gets an explicit read policy. psc_owner is the
-- migration role only; the application never connects as it.
CREATE POLICY owner_read_memberships ON membership FOR SELECT TO psc_owner USING (true);
REVOKE ALL ON FUNCTION user_memberships() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION user_memberships() TO psc_app;

-- Retention for idempotency keys (24 h). Runs as owner because rows of all tenants are purged;
-- the owner gets a DELETE-only policy for that purpose. Bounded batch per call.
CREATE POLICY owner_purge_idempotency ON idempotency_key FOR DELETE TO psc_owner USING (true);
CREATE POLICY owner_read_idempotency ON idempotency_key FOR SELECT TO psc_owner USING (true);
CREATE FUNCTION purge_idempotency_keys(p_batch integer) RETURNS integer
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  WITH doomed AS (
    SELECT tenant_id, principal_id, route, idem_key FROM idempotency_key
    WHERE created_at < now() - interval '24 hours'
    LIMIT least(greatest(p_batch, 1), 10000)),
  gone AS (
    DELETE FROM idempotency_key k USING doomed d
    WHERE k.tenant_id = d.tenant_id AND k.principal_id = d.principal_id
      AND k.route = d.route AND k.idem_key = d.idem_key
    RETURNING 1)
  SELECT count(*)::integer FROM gone
$$;
REVOKE ALL ON FUNCTION purge_idempotency_keys(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION purge_idempotency_keys(integer) TO psc_app;

-- ---------- Grants for the runtime role ----------
GRANT SELECT ON tenant, identity_provider TO psc_app;
GRANT SELECT, INSERT ON app_user TO psc_app;
GRANT INSERT ON platform_audit_event TO psc_app;
GRANT SELECT, INSERT ON audit_event TO psc_app;
GRANT SELECT, INSERT, UPDATE ON membership, invitation TO psc_app;
GRANT SELECT, INSERT, UPDATE ON organization, product, environment TO psc_app;
GRANT SELECT, INSERT, DELETE ON idempotency_key TO psc_app;
