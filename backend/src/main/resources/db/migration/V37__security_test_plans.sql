-- Milestone M7, part 1: planning and permitting security tests (FR-TEST-01/02/04/05/14/15/17, ADR-0022
-- amendment 1). Adds tables, triggers and one subject type; nothing existing changes, so the earlier program runs
-- with it. No test runs yet: jobs come with part 2.
--
-- Enforced here, independently of the Java code:
--   * A plan changes only by a new revision, whose fingerprint is that of its text. Every author stays an author.
--   * A new revision ends the permission of the earlier one.
--   * No plan contains an attacking test, and no plan uses a tool that is not switched on.
--   * The signatory signs the latest revision, is named as testing signatory by two administrators, and is no author.
--     The approver is neither an author nor the signatory, and decided the review of this signature. A permission
--     only moves forward and ends once. (People are accounts here; Core also compares their email addresses.)
--   * The checked columns of a revision agree with the text that is signed. The profile is in the text only, so
--     that no attacking one is named there is checked by Core.
--   * Nobody names themself as testing signatory, and the two administrators are different people.
--
-- Rollback (forward-only; a later migration would): end every live permission, then drop the triggers, functions and
-- tables of this file and the subject type 'test_plan'. The testing states of requirements stay as recorded.

-- ---------- Tools (platform data, no tenant) ----------
CREATE TABLE security_tool (
  tool_id     text PRIMARY KEY CHECK (tool_id ~ '^[a-z][a-z0-9-]{0,63}$'),
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  licence     text NOT NULL CHECK (length(licence) BETWEEN 1 AND 60),
  -- Only after the licence and the right to use the tool for others were checked (LICENSING_REGISTER).
  enabled     boolean NOT NULL DEFAULT false,
  -- Why it is off, for the people who plan.
  off_reason  text CHECK (length(off_reason) BETWEEN 1 AND 200),
  CHECK (enabled = (off_reason IS NULL))
);
INSERT INTO security_tool (tool_id, name, licence, enabled, off_reason) VALUES
  ('psc-web-check', 'Own checks of encryption, headers and cookies', 'own', true, NULL),
  ('zap', 'OWASP ZAP', 'Apache-2.0', false, 'Not connected yet'),
  ('testssl', 'testssl.sh', 'GPL-2.0', false, 'Replaced by our own check'),
  ('nmap', 'Nmap', 'NPSL', false, 'The licence is not checked');
GRANT SELECT ON security_tool TO psc_app;

-- ---------- Who may sign ----------
CREATE TABLE testing_signatory (
  id             uuid PRIMARY KEY,
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  membership_id  uuid NOT NULL,
  user_id        uuid NOT NULL REFERENCES app_user (id),
  proposed_by    uuid NOT NULL REFERENCES app_user (id),
  proposed_at    timestamptz NOT NULL DEFAULT now(),
  confirmed_by   uuid REFERENCES app_user (id),
  confirmed_at   timestamptz,
  ended_by       uuid REFERENCES app_user (id),
  ended_at       timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, membership_id) REFERENCES membership (tenant_id, id),
  CHECK ((confirmed_by IS NULL) = (confirmed_at IS NULL)),
  CHECK ((ended_by IS NULL) = (ended_at IS NULL)),
  CHECK (proposed_by <> user_id),
  CHECK (coalesce(confirmed_by <> user_id AND confirmed_by <> proposed_by, true))
);
CREATE UNIQUE INDEX testing_signatory_live ON testing_signatory (tenant_id, membership_id) WHERE ended_at IS NULL;

-- ---------- Plans ----------
CREATE TABLE security_test_plan (
  id             uuid PRIMARY KEY,
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  assessment_id  uuid NOT NULL,
  version_id     uuid NOT NULL,
  product_id     uuid NOT NULL,
  -- The latest revision; 0 only until the first one is written, in the same transaction.
  revision       integer NOT NULL DEFAULT 0 CHECK (revision >= 0),
  created_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  -- One plan per version of an assessment, so that a test cannot be permitted twice.
  UNIQUE (tenant_id, version_id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id)
);
CREATE TABLE security_test_plan_revision (
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  plan_id     uuid NOT NULL,
  revision    integer NOT NULL CHECK (revision >= 1),
  -- What is signed, as text: tests with tool and profile, targets, window and limits.
  content     text NOT NULL CHECK (length(content) BETWEEN 2 AND 20000),
  digest      text NOT NULL CHECK (digest = encode(sha256(convert_to(content, 'UTF8')), 'hex')),
  tool_ids    text[] NOT NULL CHECK (cardinality(tool_ids) BETWEEN 1 AND 10),
  -- Attacking tests are not offered. Opening this is a change of the database, not of a setting.
  intrusive   boolean NOT NULL CHECK (NOT intrusive),
  not_before  timestamptz NOT NULL,
  not_after   timestamptz NOT NULL,
  author_id   uuid NOT NULL REFERENCES app_user (id),
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, plan_id, revision),
  FOREIGN KEY (tenant_id, plan_id) REFERENCES security_test_plan (tenant_id, id),
  CHECK (not_after > not_before AND not_after <= not_before + interval '14 days')
);
-- At the end of every transaction the number of the plan is that of a revision that exists.
ALTER TABLE security_test_plan ADD CONSTRAINT security_test_plan_latest
  FOREIGN KEY (tenant_id, id, revision) REFERENCES security_test_plan_revision (tenant_id, plan_id, revision)
  DEFERRABLE INITIALLY DEFERRED;

-- A test the pack asks for that cannot be done, and why. It never counts as done (G14).
CREATE TABLE security_test_block (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  version_id       uuid NOT NULL,
  test_id          text NOT NULL CHECK (length(test_id) BETWEEN 1 AND 64),
  requirement_ids  text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 100),
  reason_code      text NOT NULL CHECK (reason_code IN ('tool_not_enabled', 'no_access', 'no_authorization', 'other')),
  reason           text CHECK (length(reason) BETWEEN 1 AND 2000),
  -- Null when the platform itself has no tool for the test.
  blocked_by       uuid REFERENCES app_user (id),
  created_at       timestamptz NOT NULL DEFAULT now(),
  ended_at         timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  CHECK ((reason_code = 'tool_not_enabled') = (blocked_by IS NULL)),
  CHECK (blocked_by IS NULL OR reason IS NOT NULL)
);
CREATE UNIQUE INDEX security_test_block_live ON security_test_block (tenant_id, version_id, test_id)
  WHERE ended_at IS NULL;

-- ---------- Control over the target ----------
CREATE TABLE target_ownership_proof (
  id           uuid PRIMARY KEY,
  tenant_id    uuid NOT NULL REFERENCES tenant (id),
  product_id   uuid NOT NULL,
  target       text NOT NULL CHECK (target ~ '^https://[a-z0-9.-]{1,253}(:[0-9]{1,5})?$'),
  method       text NOT NULL CHECK (method = 'http_file'),
  -- What the file has to hold; not a secret, it is published at the target.
  challenge    text NOT NULL CHECK (challenge ~ '^[A-Za-z0-9_-]{43}$'),
  status       text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'verified', 'failed')),
  created_by   uuid NOT NULL REFERENCES app_user (id),
  created_at   timestamptz NOT NULL DEFAULT now(),
  checked_at   timestamptz,
  verified_at  timestamptz,
  expires_at   timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id),
  CHECK ((status = 'verified') = (verified_at IS NOT NULL)),
  CHECK ((verified_at IS NULL) = (expires_at IS NULL)),
  CHECK (coalesce(expires_at <= verified_at + interval '90 days', true))
);
CREATE INDEX target_ownership_proof_target ON target_ownership_proof (tenant_id, product_id, target, created_at DESC);

-- ---------- Permission ----------
CREATE TABLE security_test_authorization (
  id                  uuid PRIMARY KEY,
  tenant_id           uuid NOT NULL REFERENCES tenant (id),
  plan_id             uuid NOT NULL,
  revision            integer NOT NULL,
  plan_digest         text NOT NULL CHECK (plan_digest ~ '^[a-f0-9]{64}$'),
  document_upload_id  uuid NOT NULL,
  document_sha256     text NOT NULL CHECK (document_sha256 ~ '^[a-f0-9]{64}$'),
  signed_by           uuid NOT NULL REFERENCES app_user (id),
  signed_at           timestamptz NOT NULL DEFAULT now(),
  valid_until         timestamptz NOT NULL,
  approved_by         uuid REFERENCES app_user (id),
  approved_at         timestamptz,
  status              text NOT NULL DEFAULT 'signed'
                        CHECK (status IN ('signed', 'approved', 'rejected', 'revoked', 'superseded')),
  ended_by            uuid REFERENCES app_user (id),
  ended_at            timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, plan_id, revision) REFERENCES security_test_plan_revision (tenant_id, plan_id, revision),
  FOREIGN KEY (tenant_id, document_upload_id) REFERENCES evidence_upload (tenant_id, id),
  CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
  CHECK (status <> 'approved' OR approved_by IS NOT NULL),
  CHECK (coalesce(approved_by <> signed_by, true)),
  CHECK ((status IN ('signed', 'approved')) = (ended_at IS NULL)),
  CHECK ((ended_at IS NULL) = (ended_by IS NULL)),
  CHECK (valid_until > signed_at AND valid_until <= signed_at + interval '90 days')
);
CREATE UNIQUE INDEX security_test_authorization_live ON security_test_authorization (tenant_id, plan_id)
  WHERE status IN ('signed', 'approved');

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['testing_signatory', 'security_test_plan', 'security_test_plan_revision',
      'security_test_block', 'target_ownership_proof', 'security_test_authorization'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
    EXECUTE format('CREATE TRIGGER %I BEFORE DELETE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change()', t || '_no_delete', t);
  END LOOP;
END $$;

-- Whether the user has one of the roles for the whole company, now.
CREATE FUNCTION has_company_role(p_tenant uuid, p_user uuid, p_roles text[]) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM membership m WHERE m.tenant_id = p_tenant AND m.user_id = p_user
    AND (m.valid_to IS NULL OR m.valid_to > now()) AND m.scope = '{"type":"tenant"}'::jsonb AND m.roles && p_roles)
$$;
-- Named by two administrators, and still with the role this needs. Access that ended and was given again starts
-- without the earlier naming.
CREATE FUNCTION is_testing_signatory(p_tenant uuid, p_user uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT has_company_role(p_tenant, p_user, ARRAY['org_admin', 'security_manager']) AND EXISTS (
    SELECT 1 FROM testing_signatory s JOIN membership m ON m.tenant_id = s.tenant_id AND m.id = s.membership_id
    WHERE s.tenant_id = p_tenant AND s.user_id = p_user AND s.confirmed_at IS NOT NULL AND s.ended_at IS NULL
      AND m.valid_from <= s.proposed_at)
$$;

REVOKE ALL ON FUNCTION has_company_role(uuid, uuid, text[]), is_testing_signatory(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION has_company_role(uuid, uuid, text[]), is_testing_signatory(uuid, uuid) TO psc_app;

CREATE FUNCTION check_testing_signatory() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE v_me uuid := nullif(current_setting('app.user_id', true), '')::uuid;
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.proposed_by IS DISTINCT FROM v_me OR NEW.confirmed_by IS NOT NULL OR NEW.ended_at IS NOT NULL
       OR NOT EXISTS (SELECT 1 FROM membership m WHERE m.tenant_id = NEW.tenant_id AND m.id = NEW.membership_id
         AND m.user_id = NEW.user_id)
       OR NOT has_company_role(NEW.tenant_id, NEW.proposed_by, ARRAY['org_admin']) THEN
      RAISE EXCEPTION 'psc:signatory_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.id, NEW.tenant_id, NEW.membership_id, NEW.user_id, NEW.proposed_by, NEW.proposed_at)
       IS DISTINCT FROM (OLD.id, OLD.tenant_id, OLD.membership_id, OLD.user_id, OLD.proposed_by, OLD.proposed_at)
     OR OLD.ended_at IS NOT NULL
     OR (OLD.confirmed_by IS NOT NULL AND NEW.confirmed_by IS DISTINCT FROM OLD.confirmed_by)
     OR (NEW.confirmed_by IS DISTINCT FROM OLD.confirmed_by AND (NEW.confirmed_by IS DISTINCT FROM v_me
          OR NOT has_company_role(NEW.tenant_id, NEW.confirmed_by, ARRAY['org_admin'])
          OR NOT has_company_role(NEW.tenant_id, NEW.proposed_by, ARRAY['org_admin'])))
     OR (NEW.ended_by IS NOT NULL AND NEW.ended_by IS DISTINCT FROM v_me) THEN
    RAISE EXCEPTION 'psc:signatory_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER testing_signatory_check BEFORE INSERT OR UPDATE ON testing_signatory
  FOR EACH ROW EXECUTE FUNCTION check_testing_signatory();

CREATE FUNCTION check_test_plan() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.revision <> 0 OR NOT EXISTS (SELECT 1 FROM assessment a WHERE a.tenant_id = NEW.tenant_id
        AND a.id = NEW.assessment_id AND a.product_id = NEW.product_id) THEN
      RAISE EXCEPTION 'psc:test_plan_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.id, NEW.tenant_id, NEW.assessment_id, NEW.version_id, NEW.product_id, NEW.created_at) IS DISTINCT FROM
     (OLD.id, OLD.tenant_id, OLD.assessment_id, OLD.version_id, OLD.product_id, OLD.created_at)
     OR NEW.revision <> OLD.revision + 1 THEN
    RAISE EXCEPTION 'psc:test_plan_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER security_test_plan_check BEFORE INSERT OR UPDATE ON security_test_plan
  FOR EACH ROW EXECUTE FUNCTION check_test_plan();
CREATE TRIGGER security_test_plan_closed_version BEFORE INSERT OR UPDATE ON security_test_plan
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER security_test_block_closed_version BEFORE INSERT OR UPDATE ON security_test_block
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();

CREATE FUNCTION check_test_block() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.blocked_by IS NOT NULL
       AND NEW.blocked_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
      RAISE EXCEPTION 'psc:test_block_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF OLD.ended_at IS NOT NULL OR NEW.ended_at IS NULL
     OR (NEW.id, NEW.tenant_id, NEW.version_id, NEW.test_id, NEW.requirement_ids, NEW.reason_code, NEW.reason,
         NEW.blocked_by, NEW.created_at) IS DISTINCT FROM
        (OLD.id, OLD.tenant_id, OLD.version_id, OLD.test_id, OLD.requirement_ids, OLD.reason_code, OLD.reason,
         OLD.blocked_by, OLD.created_at) THEN
    RAISE EXCEPTION 'psc:test_block_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER security_test_block_check BEFORE INSERT OR UPDATE ON security_test_block
  FOR EACH ROW EXECUTE FUNCTION check_test_block();

-- A new revision moves the plan forward (which also refuses a closed version) and ends the earlier permission.
CREATE FUNCTION add_test_plan_revision() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE v_content jsonb := NEW.content::jsonb;
BEGIN
  -- The columns say the same as the text that is signed.
  IF (v_content ->> 'planId')::uuid IS DISTINCT FROM NEW.plan_id
     OR (v_content ->> 'revision')::integer IS DISTINCT FROM NEW.revision
     OR (v_content #>> '{window,notBefore}')::timestamptz IS DISTINCT FROM NEW.not_before
     OR (v_content #>> '{window,notAfter}')::timestamptz IS DISTINCT FROM NEW.not_after
     OR ARRAY(SELECT DISTINCT t.test ->> 'tool' COLLATE "C" FROM jsonb_array_elements(v_content -> 'tests') AS t (test)
          ORDER BY 1) IS DISTINCT FROM NEW.tool_ids
     OR jsonb_array_length(v_content -> 'targets') = 0 THEN
    RAISE EXCEPTION 'psc:test_plan_invalid';
  END IF;
  IF NEW.author_id IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
     OR EXISTS (SELECT 1 FROM unnest(NEW.tool_ids) AS t (id)
       WHERE NOT EXISTS (SELECT 1 FROM security_tool s WHERE s.tool_id = t.id AND s.enabled)) THEN
    RAISE EXCEPTION 'psc:test_plan_invalid';
  END IF;
  UPDATE security_test_plan SET revision = NEW.revision WHERE tenant_id = NEW.tenant_id AND id = NEW.plan_id;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:test_plan_invalid';
  END IF;
  UPDATE security_test_authorization SET status = 'superseded', ended_at = now(), ended_by = NEW.author_id
    WHERE tenant_id = NEW.tenant_id AND plan_id = NEW.plan_id AND status IN ('signed', 'approved');
  RETURN NEW;
END $$;
CREATE TRIGGER security_test_plan_revision_insert BEFORE INSERT ON security_test_plan_revision
  FOR EACH ROW EXECUTE FUNCTION add_test_plan_revision();
CREATE TRIGGER security_test_plan_revision_no_change BEFORE UPDATE ON security_test_plan_revision
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE FUNCTION check_ownership_proof() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'pending' OR NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
    THEN
      RAISE EXCEPTION 'psc:ownership_proof_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.id, NEW.tenant_id, NEW.product_id, NEW.target, NEW.method, NEW.challenge, NEW.created_by, NEW.created_at)
       IS DISTINCT FROM
     (OLD.id, OLD.tenant_id, OLD.product_id, OLD.target, OLD.method, OLD.challenge, OLD.created_by, OLD.created_at)
     -- A proof that held is never renewed; a new one is needed.
     OR OLD.status = 'verified' OR NEW.checked_at IS DISTINCT FROM now()
     OR (NEW.verified_at IS NOT NULL AND NEW.verified_at IS DISTINCT FROM now()) THEN
    RAISE EXCEPTION 'psc:ownership_proof_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER target_ownership_proof_check BEFORE INSERT OR UPDATE ON target_ownership_proof
  FOR EACH ROW EXECUTE FUNCTION check_ownership_proof();

CREATE FUNCTION check_test_authorization() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE v_me uuid := nullif(current_setting('app.user_id', true), '')::uuid;
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'signed' OR NEW.signed_by IS DISTINCT FROM v_me
       -- The latest revision, whose window the permission covers.
       OR NOT EXISTS (SELECT 1 FROM security_test_plan p
         JOIN security_test_plan_revision r ON r.tenant_id = p.tenant_id AND r.plan_id = p.id AND r.revision = p.revision
         JOIN assessment_version v ON v.tenant_id = p.tenant_id AND v.id = p.version_id AND v.immutable_at IS NULL
         WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.plan_id AND r.revision = NEW.revision
           AND r.digest = NEW.plan_digest AND NEW.valid_until >= r.not_after)
       OR EXISTS (SELECT 1 FROM security_test_plan_revision r WHERE r.tenant_id = NEW.tenant_id
         AND r.plan_id = NEW.plan_id AND r.author_id = NEW.signed_by)
       OR NOT is_testing_signatory(NEW.tenant_id, NEW.signed_by)
       -- The signed document: handed in by the signatory for this assessment, checked and unchanged.
       OR NOT EXISTS (SELECT 1 FROM evidence_upload u
         JOIN security_test_plan p ON p.tenant_id = u.tenant_id AND p.version_id = u.version_id
         WHERE u.tenant_id = NEW.tenant_id AND u.id = NEW.document_upload_id AND p.id = NEW.plan_id
           AND u.collection_job_id IS NULL AND u.uploaded_by = NEW.signed_by AND u.stage = 'accepted' AND u.received_sha256 = NEW.document_sha256) THEN
      RAISE EXCEPTION 'psc:test_authorization_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.id, NEW.tenant_id, NEW.plan_id, NEW.revision, NEW.plan_digest, NEW.document_upload_id, NEW.document_sha256,
      NEW.signed_by, NEW.signed_at, NEW.valid_until) IS DISTINCT FROM
     (OLD.id, OLD.tenant_id, OLD.plan_id, OLD.revision, OLD.plan_digest, OLD.document_upload_id, OLD.document_sha256,
      OLD.signed_by, OLD.signed_at, OLD.valid_until)
     OR NOT ((OLD.status = 'signed' AND NEW.status IN ('approved', 'rejected', 'revoked', 'superseded'))
          OR (OLD.status = 'approved' AND NEW.status IN ('revoked', 'superseded')))
     OR (NEW.status <> 'approved' AND NEW.approved_by IS DISTINCT FROM OLD.approved_by)
     OR (NEW.ended_by IS NOT NULL AND NEW.ended_by IS DISTINCT FROM v_me)
     OR (NEW.status = 'approved' AND (NEW.approved_by IS DISTINCT FROM v_me
          OR EXISTS (SELECT 1 FROM security_test_plan_revision r WHERE r.tenant_id = NEW.tenant_id
            AND r.plan_id = NEW.plan_id AND r.author_id = NEW.approved_by)
          OR NOT is_testing_signatory(NEW.tenant_id, NEW.signed_by)
          -- The latest revision, while its window and the assessment are open, and every target still proven.
          OR NOT EXISTS (SELECT 1 FROM security_test_plan p
            JOIN security_test_plan_revision r ON r.tenant_id = p.tenant_id AND r.plan_id = p.id
              AND r.revision = p.revision
            JOIN assessment_version v ON v.tenant_id = p.tenant_id AND v.id = p.version_id AND v.immutable_at IS NULL
            WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.plan_id AND p.revision = NEW.revision
              AND r.not_after > now() AND NOT EXISTS (
                SELECT 1 FROM jsonb_array_elements_text(r.content::jsonb -> 'targets') AS x (target)
                WHERE NOT EXISTS (SELECT 1 FROM target_ownership_proof o WHERE o.tenant_id = p.tenant_id
                  AND o.product_id = p.product_id AND o.target = x.target AND o.expires_at > now())))
          -- Decided as a review, by the same person, for exactly this signature.
          OR NOT EXISTS (SELECT 1 FROM review_task t WHERE t.tenant_id = NEW.tenant_id
            AND t.kind = 'test_plan_approval' AND t.subject_ref = NEW.plan_id::text AND t.status = 'decided'
            AND t.decision = 'approve' AND t.decided_by = NEW.approved_by
            AND t.payload ->> 'authorizationId' = NEW.id::text))) THEN
    RAISE EXCEPTION 'psc:test_authorization_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER security_test_authorization_check BEFORE INSERT OR UPDATE ON security_test_authorization
  FOR EACH ROW EXECUTE FUNCTION check_test_authorization();

-- ---------- The approval is a review ----------
ALTER TABLE review_task DROP CONSTRAINT review_task_subject_type_check;
ALTER TABLE review_task ADD CONSTRAINT review_task_subject_type_check CHECK (subject_type IN ('requirement',
  'scope_decision', 'assessment_version', 'pack_advisory', 'report', 'test_plan'));
ALTER TABLE review_task ADD CONSTRAINT review_task_test_plan_subject
  CHECK ((kind = 'test_plan_approval') = (subject_type = 'test_plan'));

GRANT SELECT ON testing_signatory, security_test_plan, security_test_plan_revision, security_test_block,
  target_ownership_proof, security_test_authorization TO psc_app;
GRANT INSERT (id, tenant_id, membership_id, user_id, proposed_by) ON testing_signatory TO psc_app;
GRANT UPDATE (confirmed_by, confirmed_at, ended_by, ended_at) ON testing_signatory TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, product_id) ON security_test_plan TO psc_app;
GRANT UPDATE (revision) ON security_test_plan TO psc_app;
GRANT INSERT (tenant_id, plan_id, revision, content, digest, tool_ids, intrusive, not_before, not_after, author_id)
  ON security_test_plan_revision TO psc_app;
GRANT INSERT (id, tenant_id, version_id, test_id, requirement_ids, reason_code, reason, blocked_by)
  ON security_test_block TO psc_app;
GRANT UPDATE (ended_at) ON security_test_block TO psc_app;
GRANT INSERT (id, tenant_id, product_id, target, method, challenge, created_by) ON target_ownership_proof TO psc_app;
GRANT UPDATE (status, checked_at, verified_at, expires_at) ON target_ownership_proof TO psc_app;
GRANT INSERT (id, tenant_id, plan_id, revision, plan_digest, document_upload_id, document_sha256, signed_by, valid_until)
  ON security_test_authorization TO psc_app;
GRANT UPDATE (status, approved_by, approved_at, ended_by, ended_at) ON security_test_authorization TO psc_app;
