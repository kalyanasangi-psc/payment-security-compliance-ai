-- The invented pilot company of the guided demonstration (`make demo`); safe to run again. Company,
-- people and systems do not exist. Never used outside this machine. The people are the buttons of
-- login.html.
SET search_path = psc;
BEGIN;

INSERT INTO tenant (id, name, geography) VALUES
  ('40000000-0000-4000-8000-000000000001', 'Mossbridge Pay (invented)', 'eu')
ON CONFLICT DO NOTHING;

INSERT INTO identity_provider (id, tenant_id, issuer, idp_key, verified_domains) VALUES
  ('40000000-0000-4000-8000-000000000002', '40000000-0000-4000-8000-000000000001',
   'http://localhost:8090/local', 'mossbridge', '{mossbridge.example.test}')
ON CONFLICT DO NOTHING;

-- An invitation becomes a membership at the first sign-in. Unused ones are renewed at every start.
INSERT INTO invitation (id, tenant_id, identity_provider_id, email, kind, roles, expires_at)
SELECT i.id::uuid, p.tenant_id, p.id, i.email, 'member', ARRAY[i.role], now() + interval '30 days'
FROM (VALUES
  ('40000000-0000-4000-8000-000000000011', 'manager@mossbridge.example.test', 'compliance_manager'),
  ('40000000-0000-4000-8000-000000000012', 'owner@mossbridge.example.test', 'product_owner'),
  ('40000000-0000-4000-8000-000000000013', 'contributor@mossbridge.example.test', 'evidence_contributor'),
  ('40000000-0000-4000-8000-000000000014', 'assessor@mossbridge.example.test', 'internal_assessor'),
  ('40000000-0000-4000-8000-000000000015', 'assessor2@mossbridge.example.test', 'internal_assessor'),
  ('40000000-0000-4000-8000-000000000016', 'admin@mossbridge.example.test', 'org_admin')
) AS i (id, email, role)
JOIN identity_provider p ON p.idp_key = 'mossbridge' AND p.issuer = 'http://localhost:8090/local'
ON CONFLICT (id) DO UPDATE SET expires_at = excluded.expires_at WHERE invitation.accepted_at IS NULL;

INSERT INTO organization (id, tenant_id, name) VALUES
  ('40000000-0000-4000-8000-000000000021', '40000000-0000-4000-8000-000000000001', 'Mossbridge Europe')
ON CONFLICT DO NOTHING;

INSERT INTO product (id, tenant_id, organization_id, name) VALUES
  ('40000000-0000-4000-8000-000000000031', '40000000-0000-4000-8000-000000000001', '40000000-0000-4000-8000-000000000021', 'Ticket checkout')
ON CONFLICT DO NOTHING;

INSERT INTO environment (id, tenant_id, product_id, name, kind) VALUES
  ('40000000-0000-4000-8000-000000000041', '40000000-0000-4000-8000-000000000001', '40000000-0000-4000-8000-000000000031', 'Production', 'production')
ON CONFLICT DO NOTHING;

COMMIT;
