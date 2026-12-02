-- Increment 1.3c: admin listener (ADR-0034). Platform operators, their passkeys and step-up
-- challenges, two-person admin requests and admin idempotency. All of it is reachable only by the
-- psc_admin role: psc_app (the customer-facing path) gets no access at all.

-- ---------- Operators (workforce identities; roles come from IdP groups at sign-in) ----------
CREATE TABLE platform_operator (
  id          uuid PRIMARY KEY,
  issuer      text NOT NULL CHECK (length(issuer) <= 500),
  subject     text NOT NULL CHECK (length(subject) BETWEEN 1 AND 255),
  email       text CHECK (email IS NULL OR (email = lower(email) AND length(email) <= 320)),
  first_seen  timestamptz NOT NULL DEFAULT now(),
  last_seen   timestamptz NOT NULL DEFAULT now(),
  -- Review 1.3c H1: an operator acts only when active. New operators, and operators who enrol a
  -- first key again (after a reset or suspension), are pending until a different active
  -- platform_admin approves an operator_activation request. Disabled operators cannot sign in.
  status             text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'active', 'disabled')),
  status_changed_at  timestamptz NOT NULL DEFAULT now(),
  -- Re-review N-M1: the roles a different platform_admin approved at activation. Effective roles
  -- are the IdP groups at sign-in intersected with these, so the IdP alone cannot raise them.
  approved_roles     text[] NOT NULL DEFAULT '{}'
    CHECK (approved_roles <@ ARRAY['platform_admin', 'pack_operator', 'tenant_operator']),
  -- Incremented on every status change; an activation request is bound to it (stale requests fail).
  status_generation  bigint NOT NULL DEFAULT 0,
  UNIQUE (issuer, subject)
);

-- The one-time bootstrap of the first platform administrator (identity configured by IaC). At most
-- one row ever, so the bootstrap path cannot be used again.
CREATE TABLE operator_bootstrap (
  singleton    boolean PRIMARY KEY DEFAULT true CHECK (singleton),
  operator_id  uuid NOT NULL REFERENCES platform_operator (id),
  created_at   timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE operator_webauthn_credential (
  id                        uuid PRIMARY KEY,
  operator_id               uuid NOT NULL REFERENCES platform_operator (id),
  credential_id             bytea NOT NULL UNIQUE CHECK (length(credential_id) BETWEEN 16 AND 1023),
  attested_credential_data  bytea NOT NULL CHECK (length(attested_credential_data) <= 4096),
  sign_count                bigint NOT NULL DEFAULT 0 CHECK (sign_count >= 0),
  uv_initialized            boolean NOT NULL,
  backup_eligible           boolean,
  backup_state              boolean,
  aaguid                    uuid,
  transports                text[] NOT NULL DEFAULT '{}',
  label                     text CHECK (label IS NULL OR length(label) <= 64),
  status                    text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'suspended', 'revoked')),
  status_reason             text,
  created_at                timestamptz NOT NULL DEFAULT now(),
  last_used_at              timestamptz,
  status_changed_at         timestamptz
);
CREATE INDEX operator_webauthn_credential_operator ON operator_webauthn_credential (operator_id, status);

CREATE TABLE operator_step_up_challenge (
  id               uuid PRIMARY KEY,
  operator_id      uuid NOT NULL REFERENCES platform_operator (id),
  session_hash     text NOT NULL,
  purpose          text NOT NULL CHECK (purpose IN ('step_up', 'registration')),
  action           text NOT NULL CHECK (length(action) <= 64),
  resource_type    text NOT NULL CHECK (length(resource_type) <= 64),
  resource_id      text NOT NULL CHECK (length(resource_id) <= 200),
  resource_digest  text NOT NULL CHECK (resource_digest ~ '^[a-f0-9]{64}$'),
  challenge        bytea NOT NULL CHECK (length(challenge) = 32),
  created_at       timestamptz NOT NULL DEFAULT now(),
  expires_at       timestamptz NOT NULL,
  used_at          timestamptz
);
CREATE INDEX operator_step_up_challenge_expiry ON operator_step_up_challenge (expires_at);

-- ---------- Two-person admin requests ----------
CREATE TABLE admin_request (
  id              uuid PRIMARY KEY,
  kind            text NOT NULL CHECK (kind IN ('pack_install', 'pack_withdraw', 'tenant_provision',
                    'idp_domains_change', 'operator_credential_reset', 'operator_activation')),
  payload         jsonb NOT NULL,
  payload_sha256  text NOT NULL CHECK (payload_sha256 ~ '^[a-f0-9]{64}$'),
  requested_by    uuid NOT NULL REFERENCES platform_operator (id),
  idem_key        uuid NOT NULL,
  status          text NOT NULL DEFAULT 'pending'
                    CHECK (status IN ('pending', 'approved', 'rejected', 'expired', 'failed')),
  rationale       text CHECK (rationale IS NULL OR length(rationale) <= 2000),
  decided_by      uuid REFERENCES platform_operator (id),
  decided_at      timestamptz,
  result          jsonb,
  created_at      timestamptz NOT NULL DEFAULT now(),
  expires_at      timestamptz NOT NULL,
  row_version     bigint NOT NULL DEFAULT 1,
  UNIQUE (requested_by, idem_key),
  -- Two-person rule in the database too: nobody decides their own request.
  CHECK (coalesce(decided_by IS NULL OR decided_by <> requested_by, false)),
  CHECK (coalesce((status IN ('approved', 'rejected', 'failed')) = (decided_by IS NOT NULL AND decided_at IS NOT NULL), false))
);
CREATE INDEX admin_request_pending ON admin_request (status, expires_at);

CREATE FUNCTION check_admin_request_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'DELETE' OR OLD.status <> 'pending' THEN
    RAISE EXCEPTION 'psc:admin_request_closed';
  END IF;
  IF NEW.id <> OLD.id OR NEW.kind <> OLD.kind OR NEW.payload <> OLD.payload
     OR NEW.payload_sha256 <> OLD.payload_sha256 OR NEW.requested_by <> OLD.requested_by
     OR NEW.idem_key <> OLD.idem_key OR NEW.created_at <> OLD.created_at
     OR NEW.expires_at <> OLD.expires_at THEN
    RAISE EXCEPTION 'psc:admin_request_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER admin_request_change BEFORE UPDATE OR DELETE ON admin_request
  FOR EACH ROW EXECUTE FUNCTION check_admin_request_change();
-- The database sets the request time and expiry (24 hours); the requester cannot stretch them.
CREATE FUNCTION stamp_admin_request() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  NEW.created_at := now();
  NEW.expires_at := now() + interval '24 hours';
  NEW.status := 'pending';
  NEW.decided_by := NULL;
  NEW.decided_at := NULL;
  NEW.result := NULL;
  RETURN NEW;
END $$;
CREATE TRIGGER admin_request_stamp BEFORE INSERT ON admin_request
  FOR EACH ROW EXECUTE FUNCTION stamp_admin_request();

CREATE TABLE admin_idempotency (
  operator_id      uuid NOT NULL REFERENCES platform_operator (id),
  route            text NOT NULL CHECK (length(route) <= 300),
  idem_key         uuid NOT NULL,
  request_hash     text NOT NULL CHECK (request_hash ~ '^[a-f0-9]{64}$'),
  response_status  integer NOT NULL,
  response_body    jsonb NOT NULL,
  -- The request holding the reservation (status 0) until it stores its response (re-review N-L1).
  reservation      uuid NOT NULL,
  created_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (operator_id, route, idem_key)
);

-- ---------- Admin sessions: their own store, psc_admin only (review 1.3c M1) ----------
-- psc_app (the customer-facing role) can neither read operator session ids nor plant an
-- operator principal. Same shape as SPRING_SESSION (Spring Session JDBC).
CREATE TABLE ADMIN_SPRING_SESSION (
  PRIMARY_ID CHAR(36) NOT NULL,
  SESSION_ID CHAR(36) NOT NULL,
  CREATION_TIME BIGINT NOT NULL,
  LAST_ACCESS_TIME BIGINT NOT NULL,
  MAX_INACTIVE_INTERVAL INT NOT NULL,
  EXPIRY_TIME BIGINT NOT NULL,
  PRINCIPAL_NAME VARCHAR(100),
  CONSTRAINT ADMIN_SPRING_SESSION_PK PRIMARY KEY (PRIMARY_ID)
);
CREATE UNIQUE INDEX ADMIN_SPRING_SESSION_IX1 ON ADMIN_SPRING_SESSION (SESSION_ID);
CREATE INDEX ADMIN_SPRING_SESSION_IX2 ON ADMIN_SPRING_SESSION (EXPIRY_TIME);
CREATE INDEX ADMIN_SPRING_SESSION_IX3 ON ADMIN_SPRING_SESSION (PRINCIPAL_NAME);
CREATE TABLE ADMIN_SPRING_SESSION_ATTRIBUTES (
  SESSION_PRIMARY_ID CHAR(36) NOT NULL,
  ATTRIBUTE_NAME VARCHAR(200) NOT NULL,
  ATTRIBUTE_BYTES BYTEA NOT NULL,
  CONSTRAINT ADMIN_SPRING_SESSION_ATTRIBUTES_PK PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
  CONSTRAINT ADMIN_SPRING_SESSION_ATTRIBUTES_FK FOREIGN KEY (SESSION_PRIMARY_ID)
    REFERENCES ADMIN_SPRING_SESSION (PRIMARY_ID) ON DELETE CASCADE
);
GRANT SELECT, INSERT, UPDATE, DELETE ON ADMIN_SPRING_SESSION, ADMIN_SPRING_SESSION_ATTRIBUTES
  TO psc_admin;

-- ---------- Login requests are tagged with their listener (review 1.3c M8) ----------
-- Each listener has its own pending-login cap, and a login request is only usable on the listener
-- that created it.
ALTER TABLE oauth_login_request ADD COLUMN listener text NOT NULL DEFAULT 'customer'
  CHECK (listener IN ('customer', 'admin'));

-- ---------- psc_admin: the only role on the admin side ----------
-- Column grants: only what the admin code writes (review 1.3c L5).
GRANT SELECT, INSERT ON platform_operator TO psc_admin;
GRANT UPDATE (email, last_seen, status, status_changed_at, approved_roles, status_generation)
  ON platform_operator TO psc_admin;
GRANT SELECT, INSERT ON operator_bootstrap TO psc_admin;
GRANT SELECT, INSERT ON operator_webauthn_credential TO psc_admin;
GRANT UPDATE (sign_count, last_used_at, status, status_reason, status_changed_at)
  ON operator_webauthn_credential TO psc_admin;
GRANT SELECT, INSERT, DELETE ON operator_step_up_challenge TO psc_admin;
GRANT UPDATE (used_at) ON operator_step_up_challenge TO psc_admin;
GRANT SELECT, INSERT ON admin_request TO psc_admin;
GRANT UPDATE (status, rationale, decided_by, decided_at, result, row_version) ON admin_request TO psc_admin;
GRANT SELECT, INSERT, DELETE ON admin_idempotency TO psc_admin;
GRANT UPDATE (response_status, response_body) ON admin_idempotency TO psc_admin;

-- Pack registry (the same as the dev/test operator role psc_pack_admin).
GRANT SELECT, INSERT, UPDATE ON standard_source TO psc_admin;
GRANT SELECT, INSERT ON compliance_pack, rules_runtime_version, pack_artefact, requirement,
  testing_procedure, rule_version, pack_advisory, pack_version TO psc_admin;
GRANT UPDATE (state, state_changed_at) ON pack_version TO psc_admin;
GRANT SELECT, INSERT, DELETE ON pack_entitlement TO psc_admin;
CREATE POLICY admin_entitlements ON pack_entitlement TO psc_admin USING (true) WITH CHECK (true);
GRANT EXECUTE ON FUNCTION pack_operator_tenant_exists(uuid) TO psc_admin;
GRANT EXECUTE ON FUNCTION record_pack_operator_audit(text, text, jsonb) TO psc_admin;
GRANT EXECUTE ON FUNCTION create_advisory_review_tasks(uuid) TO psc_admin;

-- Tenant provisioning (review 1.3c M3, re-review N-M2): psc_admin cannot write tenants, IdPs,
-- invitations or tenant events directly. Two definer functions are the only path. Each acts only
-- for a pending, unexpired request of its kind whose requester and decider are different active
-- operators with the approved role and an active key; it validates the payload, takes every value
-- from it and closes the request. These bound the shape of any write; they cannot prove a human
-- two-person decision against a compromised psc_admin credential (which can insert requests).
GRANT SELECT ON tenant, identity_provider TO psc_admin;
CREATE POLICY owner_insert_invitation ON invitation FOR INSERT TO psc_owner WITH CHECK (true);

-- A verified email domain belongs to one IdP (review 1.3c M4): domains are the trust anchor for
-- guest acceptance. Enforced for every login that is a member of psc_admin (the only production
-- writer of IdPs and domains, also inside the definer functions where session_user stays the
-- login; re-review N-L2; superusers count as members of every role and are excluded); local test
-- fixtures (written by the owner or a superuser) share example domains. Concurrent claims serialise on
-- a transaction-scoped advisory lock.
CREATE FUNCTION check_idp_domains_unique() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF pg_has_role(session_user, 'psc_admin', 'MEMBER')
     AND NOT (SELECT r.rolsuper FROM pg_roles r WHERE r.rolname = session_user)
     AND cardinality(NEW.verified_domains) > 0 THEN
    PERFORM pg_advisory_xact_lock(hashtext('psc.identity_provider.verified_domains'));
    IF EXISTS (SELECT 1 FROM identity_provider
               WHERE id <> NEW.id AND verified_domains && NEW.verified_domains) THEN
      RAISE EXCEPTION 'psc:verified_domain_in_use';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER identity_provider_domains_unique
  BEFORE INSERT OR UPDATE OF verified_domains ON identity_provider
  FOR EACH ROW EXECUTE FUNCTION check_idp_domains_unique();

-- True when the operator may act with the role: active, the role approved, and an active key.
CREATE FUNCTION admin_operator_may_act(p_operator uuid, p_role text)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (
    SELECT 1 FROM platform_operator o
     WHERE o.id = p_operator AND o.status = 'active' AND p_role = ANY(o.approved_roles)
       AND EXISTS (SELECT 1 FROM operator_webauthn_credential c
                    WHERE c.operator_id = o.id AND c.status = 'active'))
$$;
REVOKE ALL ON FUNCTION admin_operator_may_act(uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION admin_operator_may_act(uuid, text) TO psc_admin;

-- The payload of a pending, unexpired request of the kind, locked. Requester and decider must be
-- different operators who both may act with the role (re-review N-M2); the request itself is then
-- closed by admin_close_request, so it can be carried out once only.
CREATE FUNCTION admin_pending_request(p_request uuid, p_kind text, p_operator uuid, p_role text)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_r admin_request%ROWTYPE;
BEGIN
  SELECT * INTO v_r FROM admin_request r
   WHERE r.id = p_request AND r.kind = p_kind AND r.status = 'pending' AND r.expires_at > now()
     AND r.requested_by <> p_operator
   FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:admin_request_not_pending';
  END IF;
  IF NOT admin_operator_may_act(v_r.requested_by, p_role)
     OR NOT admin_operator_may_act(p_operator, p_role) THEN
    RAISE EXCEPTION 'psc:admin_operator_not_allowed';
  END IF;
  RETURN v_r.payload;
END $$;
REVOKE ALL ON FUNCTION admin_pending_request(uuid, text, uuid, text) FROM PUBLIC;

CREATE FUNCTION admin_close_request(p_request uuid, p_operator uuid, p_rationale text, p_result jsonb)
RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  UPDATE admin_request
     SET status = 'approved', decided_by = p_operator, decided_at = now(),
         rationale = p_rationale, result = p_result, row_version = row_version + 1
   WHERE id = p_request
$$;
REVOKE ALL ON FUNCTION admin_close_request(uuid, uuid, text, jsonb) FROM PUBLIC;

-- Verified domains from a payload: 1-20 distinct lower-case DNS names (re-review N-M2).
CREATE FUNCTION admin_valid_domains(p_domains jsonb)
RETURNS text[] LANGUAGE plpgsql IMMUTABLE SET search_path = psc, pg_temp AS $$
DECLARE
  v text[];
BEGIN
  IF jsonb_typeof(p_domains) IS DISTINCT FROM 'array' THEN
    RAISE EXCEPTION 'psc:invalid_domains';
  END IF;
  v := ARRAY(SELECT jsonb_array_elements_text(p_domains));
  IF cardinality(v) NOT BETWEEN 1 AND 20
     OR (SELECT count(DISTINCT d) FROM unnest(v) d) <> cardinality(v)
     OR EXISTS (SELECT 1 FROM unnest(v) d
                 WHERE d !~ '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$'
                    OR length(d) > 253) THEN
    RAISE EXCEPTION 'psc:invalid_domains';
  END IF;
  RETURN v;
END $$;

CREATE FUNCTION admin_tenant_events(p_tenant uuid, p_action text, p_subject_kind text,
  p_subject uuid, p_details jsonb, p_event_type text, p_request uuid, p_correlation text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_event uuid := gen_random_uuid();
BEGIN
  INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id,
                           correlation_id, details)
    VALUES (p_tenant, NULL, p_action, 'success', p_subject_kind, p_subject::text, p_correlation,
            p_details);
  INSERT INTO outbox_event (id, tenant_id, event_type, subject_kind, subject_id, envelope)
    VALUES (v_event, p_tenant, p_event_type, p_subject_kind, p_subject::text,
            jsonb_build_object('schemaVersion', '1.0', 'eventId', v_event::text,
              'eventType', p_event_type, 'tenantId', p_tenant::text,
              'occurredAt', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
              'source', 'psc-core',
              'subject', jsonb_build_object('kind', p_subject_kind, 'id', p_subject::text),
              'relatedIds', jsonb_build_array(p_request::text),
              'correlationId', coalesce(p_correlation, 'none'),
              'idempotencyKey', v_event::text, 'orderingKey', p_tenant::text));
END $$;
REVOKE ALL ON FUNCTION admin_tenant_events(uuid, text, text, uuid, jsonb, text, uuid, text) FROM PUBLIC;

-- Creates the tenant, its IdP with the verified domains and the first administrator's pending
-- org_admin invitation bound to that IdP, with the tenant's audit and outbox events. A new tenant
-- only: nothing is written into an existing one.
CREATE FUNCTION admin_provision_tenant(p_request uuid, p_operator uuid, p_rationale text,
  p_correlation text)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_p jsonb := admin_pending_request(p_request, 'tenant_provision', p_operator, 'tenant_operator');
  v_domains text[] := admin_valid_domains(v_p -> 'verifiedDomains');
  v_email text := v_p ->> 'firstAdminEmail';
  v_issuer text := v_p -> 'idp' ->> 'issuer';
  v_tenant uuid := gen_random_uuid();
  v_idp uuid := gen_random_uuid();
  v_inv uuid := gen_random_uuid();
BEGIN
  IF coalesce(length(v_p ->> 'name'), 0) NOT BETWEEN 1 AND 200
     OR coalesce(v_p ->> 'geography', '') !~ '^[a-z]{2,8}$'
     OR coalesce(v_p -> 'idp' ->> 'idpKey', '') !~ '^[A-Za-z0-9._-]{1,64}$'
     OR coalesce(v_issuer, '') !~ '^(https://[^/?#@]+|http://(localhost|127\.0\.0\.1)(:[0-9]+)?)(/[^?#]*)?$'
     OR v_email IS NULL OR v_email <> lower(v_email)
     OR split_part(v_email, '@', 2) <> ALL(v_domains) THEN
    RAISE EXCEPTION 'psc:invalid_provisioning_request';
  END IF;
  INSERT INTO tenant (id, name, geography) VALUES (v_tenant, v_p ->> 'name', v_p ->> 'geography');
  INSERT INTO identity_provider (id, tenant_id, issuer, idp_key, verified_domains)
    VALUES (v_idp, v_tenant, v_issuer, v_p -> 'idp' ->> 'idpKey', v_domains);
  INSERT INTO invitation (id, tenant_id, identity_provider_id, email, kind, roles, expires_at)
    VALUES (v_inv, v_tenant, v_idp, v_email, 'member', ARRAY['org_admin'],
            now() + interval '7 days');
  PERFORM admin_tenant_events(v_tenant, 'provisionTenant', 'tenant', v_tenant,
    jsonb_build_object('operator', p_operator::text, 'requestId', p_request::text,
                       'idpId', v_idp::text, 'invitationId', v_inv::text),
    'tenant.provisioned', p_request, p_correlation);
  PERFORM admin_close_request(p_request, p_operator, p_rationale,
    jsonb_build_object('tenantId', v_tenant::text, 'cellsKeysQuotas', 'not_yet_available'));
  RETURN v_tenant;
END $$;
REVOKE ALL ON FUNCTION admin_provision_tenant(uuid, uuid, text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION admin_provision_tenant(uuid, uuid, text, text) TO psc_admin;

-- Replaces the verified domains of the request's IdP; NULL (request left pending) when the IdP no
-- longer exists.
CREATE FUNCTION admin_change_idp_domains(p_request uuid, p_operator uuid, p_rationale text,
  p_correlation text)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_p jsonb := admin_pending_request(p_request, 'idp_domains_change', p_operator,
                                     'tenant_operator');
  v_domains text[] := admin_valid_domains(v_p -> 'verifiedDomains');
  v_tenant uuid := (v_p ->> 'tenantId')::uuid;
  v_idp uuid;
BEGIN
  UPDATE identity_provider SET verified_domains = v_domains
   WHERE tenant_id = v_tenant AND idp_key = v_p ->> 'idpKey'
  RETURNING id INTO v_idp;
  IF v_idp IS NULL THEN
    RETURN NULL;
  END IF;
  PERFORM admin_tenant_events(v_tenant, 'changeIdpDomains', 'identity_provider', v_idp,
    jsonb_build_object('operator', p_operator::text, 'requestId', p_request::text,
                       'domains', array_to_string(v_domains, ',')),
    'identity_provider.domains_changed', p_request, p_correlation);
  PERFORM admin_close_request(p_request, p_operator, p_rationale,
    jsonb_build_object('changed', true));
  RETURN v_idp;
END $$;
REVOKE ALL ON FUNCTION admin_change_idp_domains(uuid, uuid, text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION admin_change_idp_domains(uuid, uuid, text, text) TO psc_admin;
GRANT INSERT ON platform_audit_event TO psc_admin;
