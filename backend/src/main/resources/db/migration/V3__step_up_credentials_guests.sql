-- Increment 1.2b: WebAuthn step-up, credentials, recovery, guest invitations, outbox (ADR-0032).

-- ---------- Users: verified email (guest invitations match it, ADR-0032 §9) ----------
ALTER TABLE app_user ADD COLUMN email_verified_at timestamptz;
GRANT UPDATE (email, email_verified_at) ON app_user TO psc_app;

-- ---------- Identity providers: email domains the platform verified for each IdP ----------
-- An IdP may assert any email; guest invitations are accepted only when the invited address is
-- in a domain the platform verified out of band for the guest's own IdP (ADR-0032 rev 1, H2).
ALTER TABLE identity_provider
  ADD COLUMN verified_domains text[] NOT NULL DEFAULT '{}'
    CHECK (cardinality(verified_domains) <= 50);

-- ---------- Invitations: guests, scope and validity ----------
ALTER TABLE invitation ALTER COLUMN identity_provider_id DROP NOT NULL;
ALTER TABLE invitation
  ADD COLUMN guest boolean NOT NULL DEFAULT false,
  ADD COLUMN approved_by uuid,
  ADD COLUMN scope jsonb NOT NULL DEFAULT '{"type":"tenant"}'::jsonb,
  ADD COLUMN valid_to timestamptz,
  ADD COLUMN cancelled_at timestamptz,
  ADD COLUMN cancelled_by uuid,
  -- ASCII only, so Java and PostgreSQL lower-casing always agree.
  ADD CONSTRAINT invitation_email_ascii CHECK (email ~ '^[!-~]+@[!-~]+$'),
  -- Members are bound to the tenant's IdP; guests to their email only (accepted explicitly).
  ADD CONSTRAINT invitation_binding CHECK (
    coalesce((guest AND identity_provider_id IS NULL AND kind IN ('external_assessor', 'lab', 'partner')
              AND approved_by IS NOT NULL AND valid_to IS NOT NULL)
          OR (NOT guest AND identity_provider_id IS NOT NULL AND kind = 'member'), false)),
  ADD CONSTRAINT invitation_scope CHECK (coalesce(
    scope = '{"type":"tenant"}'::jsonb
    OR (scope ->> 'type' = 'products'
        AND jsonb_typeof(scope -> 'productIds') = 'array'
        AND jsonb_array_length(scope -> 'productIds') BETWEEN 1 AND 500
        AND (scope - 'type' - 'productIds') = '{}'::jsonb), false));

-- ---------- WebAuthn credentials (per user; only the user's own rows) ----------
CREATE TABLE webauthn_credential (
  id                        uuid PRIMARY KEY,
  user_id                   uuid NOT NULL REFERENCES app_user (id),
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
CREATE INDEX webauthn_credential_user ON webauthn_credential (user_id);
ALTER TABLE webauthn_credential ENABLE ROW LEVEL SECURITY;
ALTER TABLE webauthn_credential FORCE ROW LEVEL SECURITY;
CREATE POLICY own_credentials ON webauthn_credential
  USING (user_id = nullif(current_setting('app.user_id', true), '')::uuid)
  WITH CHECK (user_id = nullif(current_setting('app.user_id', true), '')::uuid);
CREATE POLICY owner_read_credentials ON webauthn_credential FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_update_credentials ON webauthn_credential FOR UPDATE TO psc_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT ON webauthn_credential TO psc_app;
GRANT UPDATE (sign_count, last_used_at, status, status_reason, status_changed_at) ON webauthn_credential TO psc_app;

-- ---------- Single-use challenges (step-up and registration) ----------
CREATE TABLE step_up_challenge (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  user_id          uuid NOT NULL REFERENCES app_user (id),
  membership_id    uuid NOT NULL,
  session_hash     text NOT NULL,
  purpose          text NOT NULL CHECK (purpose IN ('step_up', 'registration')),
  action           text NOT NULL CHECK (length(action) <= 64),
  resource_type    text NOT NULL CHECK (length(resource_type) <= 64),
  resource_id      text NOT NULL CHECK (length(resource_id) <= 128),
  resource_digest  text NOT NULL CHECK (resource_digest ~ '^[a-f0-9]{64}$'),
  challenge        bytea NOT NULL CHECK (length(challenge) = 32),
  created_at       timestamptz NOT NULL DEFAULT now(),
  expires_at       timestamptz NOT NULL,
  used_at          timestamptz
);
CREATE INDEX step_up_challenge_expiry ON step_up_challenge (expires_at);
ALTER TABLE step_up_challenge ENABLE ROW LEVEL SECURITY;
ALTER TABLE step_up_challenge FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON step_up_challenge
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
         AND user_id = nullif(current_setting('app.user_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
              AND user_id = nullif(current_setting('app.user_id', true), '')::uuid);
CREATE POLICY owner_purge_challenges ON step_up_challenge FOR DELETE TO psc_owner USING (true);
CREATE POLICY owner_read_challenges ON step_up_challenge FOR SELECT TO psc_owner USING (true);
GRANT SELECT, INSERT ON step_up_challenge TO psc_app;
GRANT UPDATE (used_at) ON step_up_challenge TO psc_app;

-- ---------- Recovery requests (home tenant of the requester) ----------
CREATE TABLE stepup_recovery_request (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  user_id         uuid NOT NULL REFERENCES app_user (id),
  reason          text NOT NULL CHECK (length(reason) BETWEEN 1 AND 500),
  status          text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'rejected', 'completed')),
  requested_at    timestamptz NOT NULL DEFAULT now(),
  decided_by      uuid,
  decided_at      timestamptz,
  oob_method      text CHECK (oob_method IS NULL OR oob_method IN ('video_call', 'in_person', 'phone_callback', 'manager_confirmation')),
  oob_reference   text CHECK (oob_reference IS NULL OR length(oob_reference) <= 500),
  eligible_at     timestamptz,
  completed_at    timestamptz,
  CHECK (decided_by IS NULL OR decided_by <> user_id)
);
CREATE UNIQUE INDEX stepup_recovery_one_open ON stepup_recovery_request (user_id) WHERE status IN ('pending', 'approved');
ALTER TABLE stepup_recovery_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE stepup_recovery_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON stepup_recovery_request
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY owner_read_recovery ON stepup_recovery_request FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_update_recovery ON stepup_recovery_request FOR UPDATE TO psc_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT ON stepup_recovery_request TO psc_app;
GRANT UPDATE (status, decided_by, decided_at, oob_method, oob_reference, completed_at) ON stepup_recovery_request TO psc_app;

-- ---------- Transactional outbox (ADR-0002); relay arrives later ----------
CREATE TABLE outbox_event (
  id            uuid PRIMARY KEY,
  tenant_id     uuid NOT NULL REFERENCES tenant (id),
  event_type    text NOT NULL,
  subject_kind  text NOT NULL,
  subject_id    text NOT NULL,
  envelope      jsonb NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  relayed_at    timestamptz
);
ALTER TABLE outbox_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE outbox_event FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON outbox_event
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY owner_insert_outbox ON outbox_event FOR INSERT TO psc_owner WITH CHECK (true);
GRANT INSERT ON outbox_event TO psc_app;
GRANT UPDATE (cancelled_at, cancelled_by) ON invitation TO psc_app;

-- Owner write policies used only by the SECURITY DEFINER functions below.
CREATE POLICY owner_insert_audit ON audit_event FOR INSERT TO psc_owner WITH CHECK (true);
CREATE POLICY owner_insert_membership ON membership FOR INSERT TO psc_owner WITH CHECK (true);
CREATE POLICY owner_update_membership ON membership FOR UPDATE TO psc_owner USING (true) WITH CHECK (true);
CREATE POLICY owner_read_invitations ON invitation FOR SELECT TO psc_owner USING (true);
CREATE POLICY owner_update_invitations ON invitation FOR UPDATE TO psc_owner USING (true) WITH CHECK (true);

-- ---------- Guest invitations across tenants, for the signed-in user only ----------
-- A guest invitation is usable when: pending, not cancelled, not expired; addressed to the user's
-- verified email; that email's domain is verified for the user's own IdP; the granting
-- administrator still holds an active tenant-wide org_admin membership; and the user has no
-- active membership in the inviting tenant (an expired one is re-activated on acceptance).
CREATE FUNCTION guest_invitation_usable(p_inv invitation, p_user uuid) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT p_inv.guest AND p_inv.accepted_at IS NULL AND p_inv.cancelled_at IS NULL
    AND p_inv.expires_at > now()
    AND EXISTS (
      SELECT 1 FROM app_user u JOIN identity_provider idp ON idp.id = u.identity_provider_id
      WHERE u.id = p_user AND u.email_verified_at IS NOT NULL AND u.email = p_inv.email
        AND split_part(p_inv.email, '@', 2) = ANY(idp.verified_domains))
    AND EXISTS (
      SELECT 1 FROM membership a
      WHERE a.tenant_id = p_inv.tenant_id AND a.user_id = p_inv.approved_by
        AND 'org_admin' = ANY(a.roles) AND a.scope = '{"type":"tenant"}'::jsonb
        AND a.valid_from <= now() AND (a.valid_to IS NULL OR a.valid_to > now()))
    AND NOT EXISTS (
      SELECT 1 FROM membership m WHERE m.user_id = p_user AND m.tenant_id = p_inv.tenant_id
        AND (m.valid_to IS NULL OR m.valid_to > now()))
    AND EXISTS (SELECT 1 FROM tenant t WHERE t.id = p_inv.tenant_id AND t.status = 'active')
$$;
REVOKE ALL ON FUNCTION guest_invitation_usable(invitation, uuid) FROM PUBLIC;

CREATE FUNCTION my_guest_invitations()
RETURNS TABLE (invitation_id uuid, tenant_name text, kind text, roles text[], valid_to timestamptz, expires_at timestamptz)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT i.id, t.name, i.kind, i.roles, i.valid_to, i.expires_at
  FROM invitation i JOIN tenant t ON t.id = i.tenant_id
  WHERE i.guest
    AND guest_invitation_usable(i, nullif(current_setting('app.user_id', true), '')::uuid)
  ORDER BY i.created_at
$$;
REVOKE ALL ON FUNCTION my_guest_invitations() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION my_guest_invitations() TO psc_app;

-- Accepts a guest invitation for the signed-in user; writes membership, audit and outbox rows in
-- the inviting tenant atomically. Returns no row when the invitation is not usable.
CREATE FUNCTION accept_guest_invitation(p_invitation uuid, p_correlation text)
RETURNS TABLE (membership_id uuid, tenant_id uuid, tenant_name text, kind text, roles text[], valid_to timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_user uuid := nullif(current_setting('app.user_id', true), '')::uuid;
  v_inv invitation%ROWTYPE;
  v_tenant_name text;
  v_membership uuid;
  v_event uuid := gen_random_uuid();
BEGIN
  IF v_user IS NULL THEN
    RETURN;
  END IF;
  SELECT i.* INTO v_inv FROM invitation i WHERE i.id = p_invitation FOR UPDATE;
  IF NOT FOUND OR NOT guest_invitation_usable(v_inv, v_user) THEN
    RETURN;
  END IF;
  SELECT t.name INTO v_tenant_name FROM tenant t WHERE t.id = v_inv.tenant_id;
  -- Re-attestation: an expired guest membership in this tenant is re-activated in place.
  SELECT m.id INTO v_membership FROM membership m
    WHERE m.user_id = v_user AND m.tenant_id = v_inv.tenant_id AND NOT m.is_home FOR UPDATE;
  IF FOUND THEN
    UPDATE membership SET kind = v_inv.kind, roles = v_inv.roles, scope = v_inv.scope,
        valid_from = now(), valid_to = v_inv.valid_to, granted_by = v_inv.approved_by
      WHERE id = v_membership;
  ELSE
    v_membership := gen_random_uuid();
    INSERT INTO membership (id, tenant_id, user_id, kind, roles, scope, is_home, valid_to, granted_by)
      VALUES (v_membership, v_inv.tenant_id, v_user, v_inv.kind, v_inv.roles, v_inv.scope, false,
              v_inv.valid_to, v_inv.approved_by);
  END IF;
  UPDATE invitation SET accepted_at = now() WHERE id = v_inv.id;
  INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, correlation_id, details)
    VALUES (v_inv.tenant_id, v_user, 'acceptInvitation', 'success', 'membership', v_membership::text, p_correlation,
            jsonb_build_object('invitationId', v_inv.id::text));
  INSERT INTO outbox_event (id, tenant_id, event_type, subject_kind, subject_id, envelope)
    VALUES (v_event, v_inv.tenant_id, 'invitation.accepted', 'membership', v_membership::text,
            jsonb_build_object('schemaVersion', '1.0', 'eventId', v_event::text, 'eventType', 'invitation.accepted',
              'tenantId', v_inv.tenant_id::text, 'occurredAt', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
              'source', 'psc-core', 'subject', jsonb_build_object('kind', 'membership', 'id', v_membership::text),
              'relatedIds', jsonb_build_array(v_inv.id::text), 'correlationId', coalesce(p_correlation, 'none'),
              'idempotencyKey', v_event::text, 'orderingKey', v_inv.tenant_id::text));
  RETURN QUERY SELECT v_membership, v_inv.tenant_id, v_tenant_name, v_inv.kind, v_inv.roles, v_inv.valid_to;
END $$;
REVOKE ALL ON FUNCTION accept_guest_invitation(uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION accept_guest_invitation(uuid, text) TO psc_app;

-- ---------- Recovery approval: suspends the requester's credentials (another user's rows) ----------
-- Caller must be in the request's tenant (app.tenant_id) and not the requester. Authorization
-- (org_admin + step-up) is checked by Core before the call. Returns the requester's user id.
CREATE FUNCTION approve_step_up_recovery(p_request uuid, p_method text, p_reference text)
RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_admin uuid := nullif(current_setting('app.user_id', true), '')::uuid;
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_req stepup_recovery_request%ROWTYPE;
BEGIN
  SELECT * INTO v_req FROM stepup_recovery_request
    WHERE id = p_request AND tenant_id = v_tenant AND status = 'pending' FOR UPDATE;
  IF NOT FOUND OR v_admin IS NULL OR v_req.user_id = v_admin THEN
    RETURN NULL;
  END IF;
  -- Checked here too (not only in Core): the caller is an active tenant-wide org_admin of this
  -- tenant, and this is the requester's active home tenant.
  IF NOT EXISTS (
      SELECT 1 FROM membership a WHERE a.tenant_id = v_tenant AND a.user_id = v_admin
        AND 'org_admin' = ANY(a.roles) AND a.scope = '{"type":"tenant"}'::jsonb
        AND a.valid_from <= now() AND (a.valid_to IS NULL OR a.valid_to > now()))
     OR NOT EXISTS (
      SELECT 1 FROM membership h WHERE h.tenant_id = v_tenant AND h.user_id = v_req.user_id
        AND h.is_home AND h.valid_from <= now() AND (h.valid_to IS NULL OR h.valid_to > now())) THEN
    RETURN NULL;
  END IF;
  UPDATE stepup_recovery_request
    SET status = 'approved', decided_by = v_admin, decided_at = now(), oob_method = p_method,
        oob_reference = p_reference, eligible_at = now() + interval '24 hours'
    WHERE id = p_request;
  UPDATE webauthn_credential
    SET status = 'suspended', status_reason = 'recovery_approved', status_changed_at = now()
    WHERE user_id = v_req.user_id AND status = 'active';
  RETURN v_req.user_id;
END $$;
REVOKE ALL ON FUNCTION approve_step_up_recovery(uuid, text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION approve_step_up_recovery(uuid, text, text) TO psc_app;

-- Active credential count per member of the active tenant (no key material), for administrators.
CREATE FUNCTION tenant_member_credential_status()
RETURNS TABLE (user_id uuid, active_credentials integer)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT m.user_id, count(c.id) FILTER (WHERE c.status = 'active')::integer
  FROM membership m LEFT JOIN webauthn_credential c ON c.user_id = m.user_id
  WHERE m.tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid
  GROUP BY m.user_id
$$;
REVOKE ALL ON FUNCTION tenant_member_credential_status() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_member_credential_status() TO psc_app;

-- Bounded purge of expired challenges (scheduled; owner-run).
CREATE FUNCTION purge_step_up_challenges(p_batch integer) RETURNS integer
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  WITH gone AS (
    DELETE FROM step_up_challenge WHERE id IN (
      SELECT id FROM step_up_challenge WHERE expires_at < now() - interval '1 hour'
      LIMIT least(greatest(p_batch, 1), 10000))
    RETURNING 1)
  SELECT count(*)::integer FROM gone
$$;
REVOKE ALL ON FUNCTION purge_step_up_challenges(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION purge_step_up_challenges(integer) TO psc_app;
