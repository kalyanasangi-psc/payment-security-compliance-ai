-- A membership granted with immediate effect is active from its creation, whatever the clock does
-- next. Both valid_from and created_at default to now() in the inserting transaction, so they are
-- equal for an immediate grant. "valid_from <= now()" alone made such a membership look not yet
-- valid when the database clock stepped back after it was created (observed: about 50 ms), which
-- ended the new session. A future-dated grant (valid_from > created_at) still waits for the clock
-- exactly as before. valid_to is unchanged (recorded residual, ADR-0028 amendment).
--
-- The allowance is bounded: created_at may be at most 5 seconds ahead of the clock, so a larger
-- step falls back to the clock. created_at is set by the database on insert and can no longer be
-- changed (trigger below), so the application role cannot use it to start a future-dated grant
-- early (review finding M1).
--
-- The same rule is used in Core (IdentityRepository.ACTIVE). Each function below is recreated with
-- only that condition changed; CREATE OR REPLACE keeps its owner and grants.

CREATE FUNCTION membership_created_at_fixed() RETURNS trigger
LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    NEW.created_at := now();
  ELSIF NEW.created_at IS DISTINCT FROM OLD.created_at THEN
    RAISE EXCEPTION 'psc:membership_created_at_immutable';
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION membership_created_at_fixed() FROM PUBLIC;
CREATE TRIGGER membership_created_at_fixed BEFORE INSERT OR UPDATE ON membership
  FOR EACH ROW EXECUTE FUNCTION membership_created_at_fixed();

CREATE OR REPLACE FUNCTION user_memberships()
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
    AND (m.valid_from <= now() OR (m.valid_from <= m.created_at AND m.created_at <= now() + interval '5 seconds'))
    AND (m.valid_to IS NULL OR m.valid_to > now())
  ORDER BY 6 DESC, t.name
$$;

CREATE OR REPLACE FUNCTION guest_invitation_usable(p_inv invitation, p_user uuid) RETURNS boolean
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
        AND (a.valid_from <= now() OR (a.valid_from <= a.created_at AND a.created_at <= now() + interval '5 seconds'))
        AND (a.valid_to IS NULL OR a.valid_to > now()))
    AND NOT EXISTS (
      SELECT 1 FROM membership m WHERE m.user_id = p_user AND m.tenant_id = p_inv.tenant_id
        AND (m.valid_to IS NULL OR m.valid_to > now()))
    AND EXISTS (SELECT 1 FROM tenant t WHERE t.id = p_inv.tenant_id AND t.status = 'active')
$$;

CREATE OR REPLACE FUNCTION approve_step_up_recovery(p_request uuid, p_method text, p_reference text)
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
        AND (a.valid_from <= now() OR (a.valid_from <= a.created_at AND a.created_at <= now() + interval '5 seconds'))
        AND (a.valid_to IS NULL OR a.valid_to > now()))
     OR NOT EXISTS (
      SELECT 1 FROM membership h WHERE h.tenant_id = v_tenant AND h.user_id = v_req.user_id
        AND h.is_home AND (h.valid_from <= now() OR (h.valid_from <= h.created_at AND h.created_at <= now() + interval '5 seconds'))
        AND (h.valid_to IS NULL OR h.valid_to > now())) THEN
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
