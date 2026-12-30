-- Synthetic sample data for `make local`; safe to run again. Written as the local superuser, because
-- companies are created by two platform operators in the real product. Never used outside this machine.
-- The people are the buttons of login.html.
SET search_path = psc;
BEGIN;

INSERT INTO tenant (id, name, geography) VALUES
  ('10000000-0000-4000-8000-000000000001', 'Blue River Payments (sample)', 'eu'),
  ('20000000-0000-4000-8000-000000000001', 'Cedar Shop (sample)', 'eu'),
  ('30000000-0000-4000-8000-000000000003', 'Harbour Assessors (sample)', 'eu')
ON CONFLICT DO NOTHING;

INSERT INTO identity_provider (id, tenant_id, issuer, idp_key, verified_domains) VALUES
  ('10000000-0000-4000-8000-000000000002', '10000000-0000-4000-8000-000000000001',
   'http://localhost:8090/local', 'blue-river', '{blue-river.example.test}'),
  ('20000000-0000-4000-8000-000000000002', '20000000-0000-4000-8000-000000000001',
   'http://localhost:8090/local', 'cedar', '{cedar.example.test}'),
  ('30000000-0000-4000-8000-000000000004', '30000000-0000-4000-8000-000000000003',
   'http://localhost:8090/local', 'harbour', '{harbour.example.test}')
ON CONFLICT DO NOTHING;

-- An invitation becomes a membership at the first sign-in. Unused ones are renewed at every start.
INSERT INTO invitation (id, tenant_id, identity_provider_id, email, kind, roles, expires_at)
SELECT i.id::uuid, p.tenant_id, p.id, i.email, 'member', ARRAY[i.role], now() + interval '30 days'
FROM (VALUES
  ('10000000-0000-4000-8000-000000000011', 'blue-river', 'admin@blue-river.example.test', 'org_admin'),
  ('10000000-0000-4000-8000-000000000012', 'blue-river', 'manager@blue-river.example.test', 'compliance_manager'),
  ('10000000-0000-4000-8000-000000000013', 'blue-river', 'assessor@blue-river.example.test', 'internal_assessor'),
  ('10000000-0000-4000-8000-000000000014', 'blue-river', 'auditor@blue-river.example.test', 'readonly_auditor'),
  ('10000000-0000-4000-8000-000000000015', 'blue-river', 'contributor@blue-river.example.test', 'evidence_contributor'),
  ('10000000-0000-4000-8000-000000000016', 'blue-river', 'owner@blue-river.example.test', 'product_owner'),
  ('10000000-0000-4000-8000-000000000017', 'blue-river', 'assessor2@blue-river.example.test', 'internal_assessor'),
  ('10000000-0000-4000-8000-000000000018', 'blue-river', 'assessor3@blue-river.example.test', 'internal_assessor'),
  ('10000000-0000-4000-8000-000000000019', 'blue-river', 'admin2@blue-river.example.test', 'org_admin'),
  ('10000000-0000-4000-8000-00000000001a', 'blue-river', 'security@blue-river.example.test', 'security_manager'),
  ('20000000-0000-4000-8000-000000000011', 'cedar', 'admin@cedar.example.test', 'org_admin')
) AS i (id, idp_key, email, role)
JOIN identity_provider p ON p.idp_key = i.idp_key AND p.issuer = 'http://localhost:8090/local'
ON CONFLICT (id) DO UPDATE SET expires_at = excluded.expires_at WHERE invitation.accepted_at IS NULL;

INSERT INTO organization (id, tenant_id, name) VALUES
  ('10000000-0000-4000-8000-000000000021', '10000000-0000-4000-8000-000000000001', 'Blue River Europe'),
  ('10000000-0000-4000-8000-000000000022', '10000000-0000-4000-8000-000000000001', 'Blue River Gateway'),
  ('20000000-0000-4000-8000-000000000021', '20000000-0000-4000-8000-000000000001', 'Cedar Shop')
ON CONFLICT DO NOTHING;

INSERT INTO product (id, tenant_id, organization_id, name) VALUES
  ('10000000-0000-4000-8000-000000000031', '10000000-0000-4000-8000-000000000001', '10000000-0000-4000-8000-000000000021', 'Online checkout'),
  ('10000000-0000-4000-8000-000000000032', '10000000-0000-4000-8000-000000000001', '10000000-0000-4000-8000-000000000022', 'Payment gateway'),
  ('20000000-0000-4000-8000-000000000031', '20000000-0000-4000-8000-000000000001', '20000000-0000-4000-8000-000000000021', 'Web shop')
ON CONFLICT DO NOTHING;

INSERT INTO environment (id, tenant_id, product_id, name, kind) VALUES
  ('10000000-0000-4000-8000-000000000041', '10000000-0000-4000-8000-000000000001', '10000000-0000-4000-8000-000000000031', 'Production', 'production'),
  ('10000000-0000-4000-8000-000000000042', '10000000-0000-4000-8000-000000000001', '10000000-0000-4000-8000-000000000031', 'Staging', 'staging'),
  ('10000000-0000-4000-8000-000000000043', '10000000-0000-4000-8000-000000000001', '10000000-0000-4000-8000-000000000032', 'Production', 'production'),
  ('20000000-0000-4000-8000-000000000041', '20000000-0000-4000-8000-000000000001', '20000000-0000-4000-8000-000000000031', 'Production', 'production')
ON CONFLICT DO NOTHING;

COMMIT;
