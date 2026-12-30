-- Milestone M9, part 2: outside assessors and plans (FR-ASR-01/02/03/05, FR-IAM-06, FR-REP-03, FR-COM-01/02/04;
-- ADR-0009, ADR-0025 and ADR-0026 amendments). Only adds and widens, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * Only an outside assessor, with that role alone and an end date, is limited to single assessments.
--   * A qualification is recorded only for a request two platform operators agreed on, and never changes; it can
--     only be withdrawn. A company sees only those of its own members.
--   * A report is signed off by the signed-in outside assessor alone, with a qualification that is valid that day
--     for this standard, a declaration of independence for this version, and no evidence of their own in it, and
--     only while every requirement has a decided result. A sign-off never changes.
--   * A report's content never changes. Its label only moves up: "customer reviewed" needs the approved review,
--     "qualified assessor reviewed" the sign-off.
--   * A plan version never changes. Which plan a company has is added to by a request of two operators, never
--     changed. A closed month is written once, after the month has ended, and never changes.
--
-- Rollback (forward-only; a later migration would): first give every membership and invitation with the new scope an
-- end and every report with the new label its earlier one, then drop the tables, triggers and functions and narrow the
-- lists again. The earlier program treats the new scope as "no access" and does not know the new label.

-- ---------- Access to single assessments ----------
ALTER TABLE membership DROP CONSTRAINT membership_scope_check,
  ADD CONSTRAINT membership_scope_check CHECK (coalesce(
    scope = '{"type":"tenant"}'::jsonb
    OR (scope ->> 'type' = 'products'
        AND jsonb_typeof(scope -> 'productIds') = 'array'
        AND jsonb_array_length(scope -> 'productIds') BETWEEN 1 AND 500
        AND (scope - 'type' - 'productIds') = '{}'::jsonb)
    OR (scope ->> 'type' = 'assessments'
        AND jsonb_typeof(scope -> 'assessmentIds') = 'array'
        AND jsonb_array_length(scope -> 'assessmentIds') BETWEEN 1 AND 100
        AND NOT jsonb_path_exists(scope, '$.assessmentIds[*] ? (@.type() != "string")')
        AND NOT jsonb_path_exists(scope, '$.assessmentIds[*] ? (!(@ like_regex "^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$"))')
        AND (scope - 'type' - 'assessmentIds') = '{}'::jsonb
        AND kind = 'external_assessor' AND roles = ARRAY['external_assessor'] AND valid_to IS NOT NULL), false));
ALTER TABLE invitation DROP CONSTRAINT invitation_scope,
  ADD CONSTRAINT invitation_scope CHECK (coalesce(
    scope = '{"type":"tenant"}'::jsonb
    OR (scope ->> 'type' = 'products'
        AND jsonb_typeof(scope -> 'productIds') = 'array'
        AND jsonb_array_length(scope -> 'productIds') BETWEEN 1 AND 500
        AND (scope - 'type' - 'productIds') = '{}'::jsonb)
    OR (scope ->> 'type' = 'assessments'
        AND jsonb_typeof(scope -> 'assessmentIds') = 'array'
        AND jsonb_array_length(scope -> 'assessmentIds') BETWEEN 1 AND 100
        AND NOT jsonb_path_exists(scope, '$.assessmentIds[*] ? (@.type() != "string")')
        AND NOT jsonb_path_exists(scope, '$.assessmentIds[*] ? (!(@ like_regex "^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$"))')
        AND (scope - 'type' - 'assessmentIds') = '{}'::jsonb
        AND guest AND kind = 'external_assessor' AND roles = ARRAY['external_assessor']), false));

-- As in V32, and to how many assessments it is limited.
DROP FUNCTION my_guest_invitations();
CREATE FUNCTION my_guest_invitations()
RETURNS TABLE (invitation_id uuid, tenant_name text, kind text, roles text[], valid_to timestamptz,
  expires_at timestamptz, product_count integer, assessment_count integer)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT i.id, t.name, i.kind, i.roles, i.valid_to, i.expires_at,
    CASE WHEN i.scope ->> 'type' = 'products' THEN jsonb_array_length(i.scope -> 'productIds') END,
    CASE WHEN i.scope ->> 'type' = 'assessments' THEN jsonb_array_length(i.scope -> 'assessmentIds') END
  FROM invitation i JOIN tenant t ON t.id = i.tenant_id
  WHERE i.guest
    AND guest_invitation_usable(i, nullif(current_setting('app.user_id', true), '')::uuid)
  ORDER BY i.created_at
$$;
REVOKE ALL ON FUNCTION my_guest_invitations() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION my_guest_invitations() TO psc_app;

-- ---------- Requests of two operators ----------
ALTER TABLE admin_request DROP CONSTRAINT admin_request_kind_check,
  ADD CONSTRAINT admin_request_kind_check CHECK (kind IN ('pack_install', 'pack_withdraw', 'tenant_provision',
    'idp_domains_change', 'operator_credential_reset', 'operator_activation', 'assessor_qualification',
    'plan_assignment'));

-- ---------- Qualification of assessors ----------
-- It belongs to the person, not to a company, so it has no tenant.
CREATE TABLE assessor_qualification (
  id                 uuid PRIMARY KEY,
  user_id            uuid NOT NULL REFERENCES app_user (id),
  pack_id            text NOT NULL REFERENCES compliance_pack (pack_id),
  qualification      text NOT NULL CHECK (length(qualification) BETWEEN 1 AND 100),
  -- Invented, for the sample standards.
  sample             boolean NOT NULL,
  verified_until     date NOT NULL,
  evidence_note      text NOT NULL CHECK (length(evidence_note) BETWEEN 10 AND 2000),
  request_id         uuid NOT NULL UNIQUE REFERENCES admin_request (id),
  requested_by       uuid NOT NULL REFERENCES platform_operator (id),
  approved_by        uuid NOT NULL REFERENCES platform_operator (id),
  recorded_at        timestamptz NOT NULL DEFAULT now(),
  withdrawn_by       uuid REFERENCES platform_operator (id),
  withdrawn_at       timestamptz,
  withdrawal_reason  text CHECK (length(withdrawal_reason) BETWEEN 10 AND 2000),
  CHECK (requested_by <> approved_by),
  CHECK (num_nonnulls(withdrawn_by, withdrawn_at, withdrawal_reason) IN (0, 3))
);
CREATE INDEX assessor_qualification_user ON assessor_qualification (user_id, pack_id);
ALTER TABLE assessor_qualification ENABLE ROW LEVEL SECURITY;
ALTER TABLE assessor_qualification FORCE ROW LEVEL SECURITY;
-- membership is itself limited to the bound tenant.
CREATE POLICY tenant_isolation ON assessor_qualification FOR SELECT TO psc_app
  USING (EXISTS (SELECT 1 FROM membership m WHERE m.user_id = assessor_qualification.user_id
    AND m.tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid));
CREATE POLICY owner_qualifications ON assessor_qualification TO psc_owner USING (true) WITH CHECK (true);
CREATE POLICY admin_reads_qualifications ON assessor_qualification FOR SELECT TO psc_admin USING (true);
GRANT SELECT (id, user_id, pack_id, qualification, sample, verified_until, recorded_at, withdrawn_at)
  ON assessor_qualification TO psc_app;
GRANT SELECT ON assessor_qualification TO psc_admin;

CREATE FUNCTION check_qualification_change() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'DELETE' OR OLD.withdrawn_at IS NOT NULL OR NEW.withdrawn_at IS NULL
     OR (to_jsonb(NEW) - ARRAY['withdrawn_by', 'withdrawn_at', 'withdrawal_reason'])
        <> (to_jsonb(OLD) - ARRAY['withdrawn_by', 'withdrawn_at', 'withdrawal_reason']) THEN
    RAISE EXCEPTION 'psc:append_only %', TG_TABLE_NAME;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER qualification_change BEFORE UPDATE OR DELETE ON assessor_qualification
  FOR EACH ROW EXECUTE FUNCTION check_qualification_change();

-- Whether these are two different people: two operators with verified email addresses that differ.
CREATE FUNCTION admin_two_people(p_first uuid, p_second uuid) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT coalesce((SELECT a.email <> b.email FROM platform_operator a, platform_operator b
    WHERE a.id = p_first AND b.id = p_second), false)
$$;

-- Why these operators cannot record this qualification, or NULL; nothing else about the person. A standard is either
-- invented or real, so all its qualifications say the same. Once invented, always invented: a report must not lose that sentence.
CREATE FUNCTION admin_qualification_refusal(p_user uuid, p_pack text, p_sample boolean, p_operators uuid[])
RETURNS text LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT CASE
    WHEN NOT EXISTS (SELECT 1 FROM app_user u WHERE u.id = p_user)
      OR NOT EXISTS (SELECT 1 FROM compliance_pack c WHERE c.pack_id = p_pack) THEN 'UNKNOWN_SUBJECT'
    -- Without an address nobody can tell whether it is their own.
    WHEN EXISTS (SELECT 1 FROM app_user u WHERE u.id = p_user AND u.email IS NULL)
      OR EXISTS (SELECT 1 FROM platform_operator o WHERE o.id = ANY (p_operators) AND o.email IS NULL)
      THEN 'NO_EMAIL_TO_COMPARE'
    WHEN EXISTS (SELECT 1 FROM app_user u JOIN platform_operator o ON o.email = lower(u.email)
      WHERE u.id = p_user AND o.id = ANY (p_operators)) THEN 'OWN_QUALIFICATION'
    WHEN p_sample IS NULL OR EXISTS (SELECT 1 FROM assessor_qualification q
      WHERE q.pack_id = p_pack AND q.sample <> p_sample AND (q.withdrawn_at IS NULL OR q.sample)) THEN 'SAMPLE_MISMATCH'
  END
$$;

CREATE FUNCTION admin_record_assessor_qualification(p_request uuid, p_operator uuid, p_rationale text)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_p jsonb := admin_pending_request(p_request, 'assessor_qualification', p_operator, 'tenant_operator');
  v_id uuid := gen_random_uuid();
BEGIN
  -- One at a time for a standard.
  PERFORM 1 FROM compliance_pack c WHERE c.pack_id = v_p ->> 'packId' FOR UPDATE;
  IF NOT admin_two_people(p_operator, (SELECT r.requested_by FROM admin_request r WHERE r.id = p_request))
     OR coalesce((v_p ->> 'verifiedUntil')::date < (now() AT TIME ZONE 'UTC')::date, true)
     OR admin_qualification_refusal((v_p ->> 'userId')::uuid, v_p ->> 'packId', (v_p ->> 'sample')::boolean,
       ARRAY[p_operator, (SELECT r.requested_by FROM admin_request r WHERE r.id = p_request)]) IS NOT NULL THEN
    RAISE EXCEPTION 'psc:invalid_qualification_request';
  END IF;
  INSERT INTO assessor_qualification (id, user_id, pack_id, qualification, sample, verified_until, evidence_note,
      request_id, requested_by, approved_by)
    SELECT v_id, (v_p ->> 'userId')::uuid, v_p ->> 'packId', v_p ->> 'qualification', (v_p ->> 'sample')::boolean,
      (v_p ->> 'verifiedUntil')::date, v_p ->> 'evidenceNote', p_request, r.requested_by, p_operator
    FROM admin_request r WHERE r.id = p_request;
  PERFORM admin_close_request(p_request, p_operator, p_rationale, jsonb_build_object('qualificationId', v_id::text));
  RETURN v_id;
END $$;

-- One operator is enough to take a qualification away. False when there is none that still stands.
CREATE FUNCTION admin_withdraw_assessor_qualification(p_id uuid, p_operator uuid, p_reason text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT admin_operator_may_act(p_operator, 'tenant_operator') THEN
    RAISE EXCEPTION 'psc:admin_operator_not_allowed';
  END IF;
  UPDATE assessor_qualification SET withdrawn_by = p_operator, withdrawn_at = clock_timestamp(),
      withdrawal_reason = p_reason WHERE id = p_id AND withdrawn_at IS NULL;
  RETURN FOUND;
END $$;

-- ---------- Independence, notes and sign-offs ----------
CREATE TABLE independence_declaration (
  id             uuid PRIMARY KEY,
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  assessment_id  uuid NOT NULL,
  version_id     uuid NOT NULL,
  user_id        uuid NOT NULL REFERENCES app_user (id),
  -- Which text was agreed to; the texts are in the program and never change under the same number.
  text_version   smallint NOT NULL CHECK (text_version >= 1),
  declared_at    timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, version_id, user_id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id)
);

CREATE TABLE assessor_note (
  id              uuid PRIMARY KEY,
  seq             bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  assessment_id   uuid NOT NULL,
  version_id      uuid NOT NULL,
  requirement_id  text NOT NULL,
  kind            text NOT NULL CHECK (kind IN ('comment', 'evidence_needed', 'observation')),
  body            text NOT NULL CHECK (length(body) BETWEEN 1 AND 2000),
  author_id       uuid NOT NULL REFERENCES app_user (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id),
  FOREIGN KEY (tenant_id, version_id, requirement_id)
    REFERENCES requirement_status (tenant_id, version_id, requirement_id)
);
CREATE INDEX assessor_note_of ON assessor_note (tenant_id, version_id, requirement_id, seq);

CREATE TABLE assessor_sign_off (
  id                   uuid PRIMARY KEY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  report_id            uuid NOT NULL,
  assessment_id        uuid NOT NULL,
  version_id           uuid NOT NULL,
  user_id              uuid NOT NULL REFERENCES app_user (id),
  declaration_id       uuid NOT NULL,
  qualification_id     uuid NOT NULL REFERENCES assessor_qualification (id),
  -- As it stood on that day, so that the sign-off stays readable whatever happens to the qualification.
  qualification        text NOT NULL,
  qualified_until      date NOT NULL,
  sample               boolean NOT NULL,
  results_fingerprint  text NOT NULL CHECK (results_fingerprint ~ '^[a-f0-9]{64}$'),
  content_sha256       text NOT NULL CHECK (content_sha256 ~ '^[a-f0-9]{64}$'),
  signed_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, report_id),
  FOREIGN KEY (tenant_id, report_id) REFERENCES report (tenant_id, id),
  FOREIGN KEY (tenant_id, declaration_id) REFERENCES independence_declaration (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id)
);

CREATE FUNCTION is_outside_assessor(p_tenant uuid, p_user uuid, p_assessment uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM membership m JOIN assessment a ON a.tenant_id = m.tenant_id AND a.id = p_assessment
    WHERE m.tenant_id = p_tenant AND m.user_id = p_user AND m.kind = 'external_assessor'
      AND 'external_assessor' = ANY (m.roles)
      AND m.valid_from <= clock_timestamp() AND m.valid_to > clock_timestamp()
      AND (m.scope ->> 'type' = 'tenant' OR m.scope -> 'productIds' @> to_jsonb(a.product_id::text)
        OR m.scope -> 'assessmentIds' @> to_jsonb(a.id::text)))
$$;

-- Everybody who contributed evidence that this version rests on or was offered.
CREATE FUNCTION contributed_to_version(p_tenant uuid, p_assessment uuid, p_version uuid, p_user uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (
      SELECT v.id FROM evidence_version v JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id
        WHERE v.tenant_id = p_tenant AND r.assessment_id = p_assessment AND contributed_evidence(p_tenant, v.id, p_user)
      UNION ALL
      SELECT m.id FROM evidence_mapping m WHERE m.tenant_id = p_tenant AND m.version_id = p_version
        AND contributed_evidence(p_tenant, m.evidence_version_id, p_user)
      UNION ALL
      SELECT s.id FROM evidence_share s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND (s.offered_by = p_user OR contributed_evidence(p_tenant, s.evidence_version_id, p_user)))
$$;

-- Whether the finding is exactly what a person said last, on the evidence and answers of today. Not what the AI or Core
-- set, and not what a rule made of something else the person said.
CREATE FUNCTION finding_stated_by_person(p_tenant uuid, p_version uuid, p_requirement text) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT coalesce((SELECT h.source IN ('human', 'review') AND h.verdict = 'allowed' AND h.proposed_value = h.to_value
      AND EXISTS (SELECT 1 FROM status_proposal p, LATERAL evidence_basis(p_tenant, p_version, p_requirement) b
        WHERE p.tenant_id = h.tenant_id AND p.id = h.proposal_id
          AND p.evidence_versions = b.evidence_versions AND p.readings = b.readings)
    FROM requirement_status_history h WHERE h.tenant_id = p_tenant AND h.version_id = p_version
      AND h.requirement_id = p_requirement AND h.dimension = 'finding'
    ORDER BY h.row_version DESC, h.created_at DESC LIMIT 1), false)
$$;

-- Requirements without a result a person decided on. Nobody can accept that evidence is missing, so it counts when a
-- person said exactly that.
CREATE FUNCTION undecided_requirements(p_tenant uuid, p_version uuid) RETURNS integer
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT count(*)::integer FROM requirement_status s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
    AND NOT ((s.applicability = 'not_applicable' AND s.finding = 'not_applicable')
      OR (s.applicability = 'applicable' AND s.finding IN ('satisfied', 'not_satisfied') AND s.accepted_by IS NOT NULL)
      OR (s.applicability = 'applicable' AND s.finding IN ('insufficient_evidence', 'missing_evidence')
        AND finding_stated_by_person(s.tenant_id, s.version_id, s.requirement_id)))
$$;

CREATE FUNCTION check_assessor_record() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE
  v_user uuid := nullif(current_setting('app.user_id', true), '')::uuid;
  v_report report%ROWTYPE;
  v_qualification assessor_qualification%ROWTYPE;
BEGIN
  IF TG_TABLE_NAME = 'assessor_note' THEN
    IF NEW.author_id IS DISTINCT FROM v_user THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    NEW.created_at := clock_timestamp();
    RETURN NEW;
  END IF;
  IF NEW.user_id IS DISTINCT FROM v_user THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NOT is_outside_assessor(NEW.tenant_id, NEW.user_id, NEW.assessment_id) THEN
    RAISE EXCEPTION 'psc:sign_off_not_assessor';
  END IF;
  IF TG_TABLE_NAME = 'independence_declaration' THEN
    NEW.declared_at := clock_timestamp();
    RETURN NEW;
  END IF;
  -- Nobody changes the results while they are looked at (requirement writers take this lock shared).
  PERFORM 1 FROM assessment_version v WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.version_id FOR UPDATE;
  SELECT * INTO v_report FROM report r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.report_id;
  IF NOT FOUND OR v_report.assessment_id <> NEW.assessment_id OR v_report.version_id <> NEW.version_id
     OR v_report.results_fingerprint <> NEW.results_fingerprint
     OR v_report.content_sha256 <> NEW.content_sha256 THEN
    RAISE EXCEPTION 'psc:sign_off_invalid';
  END IF;
  SELECT q.id, q.user_id, q.pack_id, q.qualification, q.sample, q.verified_until, q.withdrawn_at
    INTO v_qualification.id, v_qualification.user_id, v_qualification.pack_id, v_qualification.qualification,
      v_qualification.sample, v_qualification.verified_until, v_qualification.withdrawn_at
    FROM assessor_qualification q
    JOIN assessment_pack ap ON ap.tenant_id = NEW.tenant_id AND ap.version_id = NEW.version_id
    JOIN pack_version pv ON pv.id = ap.pack_version_id AND pv.pack_id = q.pack_id
    WHERE q.id = NEW.qualification_id AND q.user_id = NEW.user_id;
  IF NOT FOUND OR v_qualification.withdrawn_at IS NOT NULL
     OR v_qualification.verified_until < (clock_timestamp() AT TIME ZONE 'UTC')::date
     OR (NEW.qualification, NEW.qualified_until, NEW.sample) IS DISTINCT FROM
        (v_qualification.qualification, v_qualification.verified_until, v_qualification.sample) THEN
    RAISE EXCEPTION 'psc:sign_off_not_qualified';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM independence_declaration d WHERE d.tenant_id = NEW.tenant_id
      AND d.id = NEW.declaration_id AND d.version_id = NEW.version_id AND d.user_id = NEW.user_id) THEN
    RAISE EXCEPTION 'psc:sign_off_no_declaration';
  END IF;
  -- Whichever of their accounts they used.
  IF EXISTS (SELECT 1 FROM app_user a JOIN app_user b ON lower(b.email) = lower(a.email) OR b.id = a.id
      WHERE a.id = NEW.user_id AND contributed_to_version(NEW.tenant_id, NEW.assessment_id, NEW.version_id, b.id)) THEN
    RAISE EXCEPTION 'psc:sign_off_own_evidence';
  END IF;
  IF undecided_requirements(NEW.tenant_id, NEW.version_id) > 0 THEN
    RAISE EXCEPTION 'psc:sign_off_undecided';
  END IF;
  NEW.signed_at := clock_timestamp();
  RETURN NEW;
END $$;

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['independence_declaration', 'assessor_note', 'assessor_sign_off'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
    EXECUTE format('CREATE TRIGGER %I BEFORE INSERT ON %I FOR EACH ROW EXECUTE FUNCTION check_assessor_record()',
      t || '_insert', t);
    EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW
      EXECUTE FUNCTION reject_assessment_record_change()', t || '_append_only', t);
  END LOOP;
END $$;
GRANT SELECT ON independence_declaration, assessor_note, assessor_sign_off TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, user_id, text_version) ON independence_declaration TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, requirement_id, kind, body, author_id)
  ON assessor_note TO psc_app;
GRANT INSERT (id, tenant_id, report_id, assessment_id, version_id, user_id, declaration_id, qualification_id,
  qualification, qualified_until, sample, results_fingerprint, content_sha256) ON assessor_sign_off TO psc_app;

-- ---------- The new label ----------
DO $$
DECLARE c record;
BEGIN
  FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'report'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%customer_reviewed%' LOOP
    EXECUTE format('ALTER TABLE report DROP CONSTRAINT %I', c.conname);
  END LOOP;
END $$;
ALTER TABLE report
  ADD CONSTRAINT report_label_check CHECK (label IN ('internal_readiness', 'customer_reviewed',
    'qualified_assessor_reviewed')),
  ADD CONSTRAINT report_approval_check CHECK ((approved_by IS NULL) = (approved_at IS NULL)
    AND (label <> 'internal_readiness' OR approved_by IS NULL)
    AND (label <> 'customer_reviewed' OR approved_by IS NOT NULL));

CREATE OR REPLACE FUNCTION check_report_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF (to_jsonb(NEW) - ARRAY['label', 'approved_by', 'approved_at'])
     <> (to_jsonb(OLD) - ARRAY['label', 'approved_by', 'approved_at']) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  IF NEW.approved_by IS DISTINCT FROM OLD.approved_by THEN
    -- The customer's review; a report an assessor signed off keeps that label.
    IF OLD.approved_by IS NOT NULL
       OR NEW.approved_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
       OR NEW.label <> (CASE OLD.label WHEN 'internal_readiness' THEN 'customer_reviewed' ELSE OLD.label END)
       OR NOT EXISTS (SELECT 1 FROM review_task t WHERE t.tenant_id = NEW.tenant_id AND t.version_id = NEW.version_id
                 AND t.kind = 'report_approval' AND t.subject_ref = NEW.id::text AND t.status = 'decided'
                 AND t.decision = 'approve' AND t.decided_by = NEW.approved_by) THEN
      RAISE EXCEPTION 'psc:report_invalid';
    END IF;
    NEW.approved_at := now();
    RETURN NEW;
  END IF;
  IF OLD.label = 'qualified_assessor_reviewed' OR NEW.label <> 'qualified_assessor_reviewed'
     OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
     OR NOT EXISTS (SELECT 1 FROM assessor_sign_off s WHERE s.tenant_id = NEW.tenant_id AND s.report_id = NEW.id
                    AND s.user_id = nullif(current_setting('app.user_id', true), '')::uuid) THEN
    RAISE EXCEPTION 'psc:report_invalid';
  END IF;
  RETURN NEW;
END $$;

-- ---------- Plans ----------
CREATE TABLE plan_version (
  id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  plan_id               text NOT NULL CHECK (plan_id ~ '^[a-z][a-z0-9-]{1,31}$'),
  version_no            integer NOT NULL CHECK (version_no >= 1),
  name                  text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  -- Invented prices.
  sample                boolean NOT NULL,
  currency              text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  -- Whole cents a month, and for every booked standard on top.
  price_cents           bigint NOT NULL CHECK (price_cents BETWEEN 0 AND 100000000),
  standard_price_cents  bigint NOT NULL CHECK (standard_price_cents BETWEEN 0 AND 100000000),
  trial_days            smallint NOT NULL CHECK (trial_days BETWEEN 0 AND 90),
  ai_cost_usd           integer NOT NULL CHECK (ai_cost_usd BETWEEN 1 AND 100000),
  ai_runs               integer NOT NULL CHECK (ai_runs BETWEEN 1 AND 1000),
  storage_gb            integer NOT NULL CHECK (storage_gb BETWEEN 1 AND 100000),
  assessments           integer NOT NULL CHECK (assessments BETWEEN 1 AND 100000),
  requests_person       integer NOT NULL CHECK (requests_person BETWEEN 60 AND 100000),
  requests_company      integer NOT NULL CHECK (requests_company BETWEEN 60 AND 1000000),
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (plan_id, version_no)
);
CREATE TRIGGER plan_version_append_only BEFORE UPDATE OR DELETE ON plan_version
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
INSERT INTO plan_version (plan_id, version_no, name, sample, currency, price_cents, standard_price_cents, trial_days,
    ai_cost_usd, ai_runs, storage_gb, assessments, requests_person, requests_company) VALUES
  ('starter', 1, 'Starter (sample)', true, 'USD', 19900, 9900, 14, 10, 1, 5, 5, 600, 1500),
  ('business', 1, 'Business (sample)', true, 'USD', 59900, 14900, 30, 25, 3, 10, 50, 600, 3000);

-- The newest one counts. A company without any has the base plan: the limits of the settings, no price, no end.
CREATE TABLE subscription (
  id               uuid PRIMARY KEY,
  seq              bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  plan_version_id  uuid NOT NULL REFERENCES plan_version (id),
  trial            boolean NOT NULL,
  starts_at        timestamptz NOT NULL DEFAULT clock_timestamp(),
  -- The last day (UTC) of the plan; null: open.
  ends_on          date,
  request_id       uuid NOT NULL UNIQUE REFERENCES admin_request (id),
  UNIQUE (tenant_id, id),
  CHECK (NOT trial OR ends_on IS NOT NULL)
);
CREATE INDEX subscription_of ON subscription (tenant_id, seq DESC);
CREATE UNIQUE INDEX subscription_one_trial ON subscription (tenant_id) WHERE trial;

-- When a standard was booked. pack_entitlement says what is booked now; this keeps what was.
CREATE TABLE standard_booking (
  id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id  uuid NOT NULL REFERENCES tenant (id),
  pack_id    text NOT NULL REFERENCES compliance_pack (pack_id),
  booked_at  timestamptz NOT NULL,
  ended_at   timestamptz,
  CHECK (ended_at >= booked_at)
);
CREATE UNIQUE INDEX standard_booking_open ON standard_booking (tenant_id, pack_id) WHERE ended_at IS NULL;

-- A closed month. No invoice, and nothing is collected.
CREATE TABLE billing_statement (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  -- The first day of the month (UTC).
  period          date NOT NULL CHECK (extract(day FROM period) = 1),
  currency        text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  total_cents     bigint NOT NULL CHECK (total_cents >= 0),
  content         text NOT NULL CHECK (octet_length(content) BETWEEN 2 AND 1048576),
  content_sha256  text NOT NULL CHECK (content_sha256 = encode(sha256(convert_to(content, 'UTF8')), 'hex')),
  closed_at       timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  UNIQUE (tenant_id, period)
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['subscription', 'standard_booking', 'billing_statement'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;
CREATE POLICY owner_subscriptions ON subscription TO psc_owner USING (true) WITH CHECK (true);
CREATE POLICY owner_bookings ON standard_booking TO psc_owner USING (true) WITH CHECK (true);
CREATE POLICY owner_reads_statements ON billing_statement FOR SELECT TO psc_owner USING (true);
CREATE POLICY admin_reads_subscriptions ON subscription FOR SELECT TO psc_admin USING (true);
CREATE TRIGGER subscription_append_only BEFORE UPDATE OR DELETE ON subscription
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER billing_statement_append_only BEFORE UPDATE OR DELETE ON billing_statement
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE FUNCTION check_billing_statement() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF (clock_timestamp() AT TIME ZONE 'UTC') < NEW.period + interval '1 month'
     OR NEW.total_cents IS DISTINCT FROM (SELECT coalesce(sum((l ->> 'amountCents')::bigint), 0)
          FROM jsonb_array_elements(NEW.content::jsonb -> 'lines') AS e (l)) THEN
    RAISE EXCEPTION 'psc:billing_statement_invalid';
  END IF;
  NEW.closed_at := clock_timestamp();
  RETURN NEW;
END $$;
CREATE TRIGGER billing_statement_insert BEFORE INSERT ON billing_statement
  FOR EACH ROW EXECUTE FUNCTION check_billing_statement();

CREATE FUNCTION record_standard_booking() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    INSERT INTO standard_booking (tenant_id, pack_id, booked_at)
      VALUES (NEW.tenant_id, NEW.pack_id, clock_timestamp());
  ELSE
    UPDATE standard_booking SET ended_at = clock_timestamp()
      WHERE tenant_id = OLD.tenant_id AND pack_id = OLD.pack_id AND ended_at IS NULL;
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER pack_entitlement_booking AFTER INSERT OR DELETE ON pack_entitlement
  FOR EACH ROW EXECUTE FUNCTION record_standard_booking();
-- What is booked today; the owner reads the table only inside this transaction.
ALTER TABLE pack_entitlement NO FORCE ROW LEVEL SECURITY;
INSERT INTO standard_booking (tenant_id, pack_id, booked_at) SELECT tenant_id, pack_id, granted_at FROM pack_entitlement;
ALTER TABLE pack_entitlement FORCE ROW LEVEL SECURITY;

CREATE FUNCTION admin_assign_plan(p_request uuid, p_operator uuid, p_rationale text, p_correlation text)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_p jsonb := admin_pending_request(p_request, 'plan_assignment', p_operator, 'tenant_operator');
  v_tenant uuid := (v_p ->> 'tenantId')::uuid;
  v_trial boolean := (v_p ->> 'trial')::boolean;
  v_today date := (clock_timestamp() AT TIME ZONE 'UTC')::date;
  v_ends date := (v_p ->> 'endsOn')::date;
  v_plan plan_version%ROWTYPE;
  v_id uuid := gen_random_uuid();
BEGIN
  -- One at a time for a company, so that the newest is the one decided last.
  PERFORM 1 FROM tenant t WHERE t.id = v_tenant AND t.status = 'active' FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:invalid_plan_request';
  END IF;
  SELECT * INTO v_plan FROM plan_version
    WHERE plan_id = v_p ->> 'planId' AND version_no = (v_p ->> 'planVersion')::integer;
  IF NOT FOUND OR v_trial IS NULL OR v_ends < v_today
     OR NOT admin_two_people(p_operator, (SELECT r.requested_by FROM admin_request r WHERE r.id = p_request))
     OR (v_trial AND (v_plan.trial_days = 0 OR v_ends IS NOT NULL
       OR EXISTS (SELECT 1 FROM subscription s WHERE s.tenant_id = v_tenant AND s.trial)))
     OR EXISTS (SELECT 1 FROM subscription s JOIN plan_version o ON o.id = s.plan_version_id
          WHERE s.tenant_id = v_tenant AND o.currency <> v_plan.currency) THEN
    RAISE EXCEPTION 'psc:invalid_plan_request';
  END IF;
  INSERT INTO subscription (id, tenant_id, plan_version_id, trial, ends_on, request_id)
    VALUES (v_id, v_tenant, v_plan.id, v_trial,
      CASE WHEN v_trial THEN v_today + (v_plan.trial_days - 1) ELSE v_ends END, p_request);
  PERFORM admin_tenant_events(v_tenant, 'assignPlan', 'subscription', v_id,
    jsonb_build_object('operator', p_operator::text, 'requestId', p_request::text, 'planId', v_plan.plan_id,
      'planVersion', v_plan.version_no::text, 'trial', v_trial::text), 'plan.assigned', p_request, p_correlation);
  PERFORM admin_close_request(p_request, p_operator, p_rationale, jsonb_build_object('subscriptionId', v_id::text));
  RETURN v_id;
END $$;

-- Companies with a month that ended more than a day ago and is not closed yet: it only announces them, in their own
-- tenant; closing a month twice is impossible.
CREATE FUNCTION announce_statements_due(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_count integer := 0;
  v_last date := (date_trunc('month', (now() AT TIME ZONE 'UTC') - interval '1 day') - interval '1 month')::date;
BEGIN
  FOR r IN
    SELECT f.tenant_id FROM (SELECT s.tenant_id, date_trunc('month', min(s.starts_at) AT TIME ZONE 'UTC')::date AS first
        FROM subscription s GROUP BY s.tenant_id) f
      WHERE f.first <= v_last AND (SELECT count(*) FROM billing_statement b WHERE b.tenant_id = f.tenant_id)
        < (extract(year FROM age(v_last, f.first)) * 12 + extract(month FROM age(v_last, f.first)) + 1)
      -- In no order, so that companies whose month cannot be closed do not keep the others waiting.
      ORDER BY random() LIMIT least(greatest(p_batch, 1), 1000)
  LOOP
    PERFORM announce_event(r.tenant_id, 'statement.due', 'tenant', r.tenant_id, '[]'::jsonb);
    v_count := v_count + 1;
  END LOOP;
  RETURN v_count;
END $$;

GRANT SELECT ON plan_version TO psc_app, psc_admin;
GRANT SELECT ON subscription, standard_booking, billing_statement TO psc_app;
GRANT SELECT ON subscription TO psc_admin;
GRANT INSERT (id, tenant_id, period, currency, total_cents, content, content_sha256) ON billing_statement TO psc_app;

-- ---------- Notices ----------
ALTER TABLE notification DROP CONSTRAINT notification_kind_check,
  ADD CONSTRAINT notification_kind_check CHECK (kind IN ('review_waiting', 'review_decided', 'evidence_requested',
    'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon', 'overdue',
    'key_suspended', 'recovery_requested', 'limit_near', 'limit_reached', 'connection_paused', 'look_again',
    'assessor_note'));
ALTER TABLE notification DROP CONSTRAINT notification_subject_kind_check,
  ADD CONSTRAINT notification_subject_kind_check CHECK (subject_kind IN ('review_task', 'evidence_request',
    'evidence_upload', 'remediation', 'agent_run', 'webauthn_credential', 'recovery_request', 'quota',
    'connection', 'assessment', 'assessor_note'));
ALTER TABLE notification_preference DROP CONSTRAINT notification_preference_kind_check,
  ADD CONSTRAINT notification_preference_kind_check CHECK (kind IN ('review_waiting', 'review_decided',
    'evidence_requested', 'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon',
    'overdue', 'limit_near', 'limit_reached', 'connection_paused', 'look_again', 'assessor_note'));

-- ---------- Who may call what ----------
REVOKE ALL ON FUNCTION admin_two_people(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_qualification_refusal(uuid, text, boolean, uuid[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_record_assessor_qualification(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_withdraw_assessor_qualification(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_assign_plan(uuid, uuid, text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION announce_statements_due(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION record_standard_booking() FROM PUBLIC;
REVOKE ALL ON FUNCTION finding_stated_by_person(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION is_outside_assessor(uuid, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION contributed_to_version(uuid, uuid, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION undecided_requirements(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION admin_qualification_refusal(uuid, text, boolean, uuid[]) TO psc_admin;
GRANT EXECUTE ON FUNCTION admin_record_assessor_qualification(uuid, uuid, text) TO psc_admin;
GRANT EXECUTE ON FUNCTION admin_withdraw_assessor_qualification(uuid, uuid, text) TO psc_admin;
GRANT EXECUTE ON FUNCTION admin_assign_plan(uuid, uuid, text, text) TO psc_admin;
GRANT EXECUTE ON FUNCTION announce_statements_due(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION is_outside_assessor(uuid, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION contributed_to_version(uuid, uuid, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION undecided_requirements(uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION finding_stated_by_person(uuid, uuid, text) TO psc_app;
