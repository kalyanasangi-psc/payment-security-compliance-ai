-- What two platform operators decide in the real product (ADR-0032): an outside assessor's
-- qualification and a company's plan. For `make local` two invented operators, who cannot sign in
-- anywhere, decide through the same database functions; safe to run again. Everything is invented.
SET search_path = psc;
BEGIN;

INSERT INTO platform_operator (id, issuer, subject, email, status, approved_roles) VALUES
  ('30000000-0000-4000-8000-000000000001', 'sample:no-sign-in', 'first', 'first@operators.example.test', 'active', '{tenant_operator}'),
  ('30000000-0000-4000-8000-000000000002', 'sample:no-sign-in', 'second', 'second@operators.example.test', 'active', '{tenant_operator}')
ON CONFLICT (id) DO UPDATE SET email = excluded.email;
-- Random bytes instead of a key: nobody can sign with it.
INSERT INTO operator_webauthn_credential (id, operator_id, credential_id, attested_credential_data, uv_initialized)
SELECT gen_random_uuid(), o.id, uuid_send(gen_random_uuid()), uuid_send(gen_random_uuid()), true
FROM platform_operator o WHERE o.issuer = 'sample:no-sign-in'
  AND NOT EXISTS (SELECT 1 FROM operator_webauthn_credential c WHERE c.operator_id = o.id);

-- The outside assessor exists before the first sign-in, so that the qualification can be recorded.
INSERT INTO app_user (id, identity_provider_id, subject, email)
SELECT '30000000-0000-4000-8000-000000000011', p.id, 'harbour-assessor', 'assessor@harbour.example.test'
FROM identity_provider p WHERE p.idp_key = 'harbour' AND p.issuer = 'http://localhost:8090/local'
ON CONFLICT DO NOTHING;
INSERT INTO membership (id, tenant_id, user_id, kind, roles, scope, is_home, valid_to)
SELECT '30000000-0000-4000-8000-000000000012', '30000000-0000-4000-8000-000000000003', u.id, 'member',
  '{readonly_auditor}', '{"type":"tenant"}', true, now() + interval '1 year'
FROM app_user u WHERE u.subject = 'harbour-assessor'
ON CONFLICT (id) DO UPDATE SET valid_to = excluded.valid_to;

CREATE FUNCTION pg_temp.asked(p_kind text, p_payload jsonb) RETURNS uuid LANGUAGE sql AS $$
  INSERT INTO psc.admin_request (id, kind, payload, payload_sha256, requested_by, idem_key, expires_at)
  VALUES (gen_random_uuid(), p_kind, p_payload, encode(sha256(convert_to(p_payload::text, 'UTF8')), 'hex'),
    '30000000-0000-4000-8000-000000000001', gen_random_uuid(), now() + interval '1 day')
  RETURNING id
$$;

DO $$
DECLARE
  v_assessor uuid := (SELECT id FROM app_user WHERE subject = 'harbour-assessor');
  v_company uuid := '10000000-0000-4000-8000-000000000001';
  v_second uuid := '30000000-0000-4000-8000-000000000002';
  v_request uuid;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM assessor_qualification q WHERE q.user_id = v_assessor AND q.pack_id = 'sds-1'
      AND q.withdrawn_at IS NULL AND q.verified_until > current_date + 30) THEN
    v_request := pg_temp.asked('assessor_qualification', jsonb_build_object('userId', v_assessor, 'packId', 'sds-1',
      'qualification', 'Sample assessor of sds-1', 'sample', true, 'verifiedUntil', current_date + 365,
      'evidenceNote', 'Invented for the sample data, nothing was checked'));
    PERFORM admin_record_assessor_qualification(v_request, v_second, 'Sample data');
  END IF;
  IF NOT EXISTS (SELECT 1 FROM subscription s WHERE s.tenant_id = v_company) THEN
    v_request := pg_temp.asked('plan_assignment', jsonb_build_object('tenantId', v_company, 'planId', 'business',
      'planVersion', 1, 'trial', false));
    PERFORM admin_assign_plan(v_request, v_second, 'Sample data', 'local');
  END IF;
END $$;

COMMIT;
