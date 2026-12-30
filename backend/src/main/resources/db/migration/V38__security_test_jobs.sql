-- Milestone M7, part 2: running permitted security tests (FR-TEST-06/07/08/10/11/16, ADR-0012 amendment 1). Adds
-- a table, columns and triggers, and widens three checks; the earlier program runs with it, but starts no test.
--
-- Enforced here, independently of the Java code:
--   * A job exists only for a test, tool, profile and target of the latest revision of a plan, under its approved
--     permission, inside its time window, with a proof of control that is still valid, and not for a blocked test.
--   * One job of a plan at a time. A job moves only forward and ends once.
--   * The end of a signatory ends what they signed. Whatever ends the permission cancels its jobs, so that nothing they did can become evidence.
--   * Evidence from a test belongs to a job that handed in a result, whose checksum is that of the file that arrived,
--     and has trust level T3. It replaces only evidence of the same test in the same version of the assessment.
--   * Whoever started the test or wrote its plan records neither what its evidence shows nor confirms a result on it.
--   * The testing service learns a job's tenant only through test_job_tenant, and only while it holds the job.
--
-- Rollback (forward-only; a later migration would): cancel every live job, then drop the triggers, functions, columns
-- and table of this file. Evidence of finished tests stays and names its source in its provenance.

-- ---------- Tools ----------
-- The exact version and image that run. Null for our own check, whose image is built here (Core is told its id).
ALTER TABLE security_tool ADD COLUMN version text CHECK (length(version) BETWEEN 1 AND 64);
ALTER TABLE security_tool ADD COLUMN image text CHECK (image ~ '^[a-z0-9./-]+@sha256:[a-f0-9]{64}$');
UPDATE security_tool SET version = 'psc-web-check-1.0.0' WHERE tool_id = 'psc-web-check';
UPDATE security_tool SET version = '2.17.1', enabled = true, off_reason = NULL,
    image = 'ghcr.io/zaproxy/zaproxy@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c'
  WHERE tool_id = 'zap';

-- ---------- Jobs ----------
CREATE TABLE security_test_job (
  id                uuid PRIMARY KEY,
  tenant_id         uuid NOT NULL REFERENCES tenant (id),
  plan_id           uuid NOT NULL,
  version_id        uuid NOT NULL,
  authorization_id  uuid NOT NULL,
  test_id           text NOT NULL CHECK (length(test_id) BETWEEN 1 AND 64),
  requirement_ids   text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 100),
  tool_id           text NOT NULL REFERENCES security_tool (tool_id),
  profile_id        text NOT NULL CHECK (length(profile_id) BETWEEN 1 AND 100),
  target            text NOT NULL,
  requested_by      uuid NOT NULL REFERENCES app_user (id),
  status            text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'running', 'checking', 'completed',
                      'failed', 'cancelled', 'blocked')),
  lease             uuid,
  lease_until       timestamptz,
  tool_version      text CHECK (length(tool_version) BETWEEN 1 AND 100),
  requests          integer CHECK (requests >= 0),
  result_sha256     text CHECK (result_sha256 ~ '^[a-f0-9]{64}$'),
  evidence_id       uuid,
  error             text CHECK (error ~ '^[a-z][a-z0-9_]{0,63}$'),
  cancelled_by      uuid REFERENCES app_user (id),
  created_at        timestamptz NOT NULL DEFAULT now(),
  started_at        timestamptz,
  -- When the test itself was over; its file is checked after that.
  tested_at         timestamptz,
  finished_at       timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, plan_id) REFERENCES security_test_plan (tenant_id, id),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, authorization_id) REFERENCES security_test_authorization (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id),
  CHECK ((lease IS NULL) = (lease_until IS NULL)),
  CHECK ((lease IS NULL) = (started_at IS NULL)),
  CHECK (status <> 'queued' OR lease IS NULL),
  CHECK (status NOT IN ('running', 'checking', 'completed') OR lease IS NOT NULL),
  CHECK ((status IN ('completed', 'failed', 'cancelled', 'blocked')) = (finished_at IS NOT NULL)),
  CHECK ((status IN ('failed', 'cancelled', 'blocked')) = (error IS NOT NULL)),
  CHECK ((result_sha256 IS NULL) = (tested_at IS NULL)),
  CHECK (status NOT IN ('checking', 'completed') OR (result_sha256 IS NOT NULL AND tool_version IS NOT NULL)),
  CHECK ((status = 'completed') = (evidence_id IS NOT NULL))
);
CREATE UNIQUE INDEX security_test_job_one ON security_test_job (tenant_id, plan_id)
  WHERE status IN ('queued', 'running', 'checking');
CREATE INDEX security_test_job_queue ON security_test_job (created_at) WHERE status IN ('queued', 'running', 'checking');
CREATE INDEX security_test_job_ended ON security_test_job (finished_at) WHERE finished_at IS NOT NULL;
CREATE INDEX security_test_job_list ON security_test_job (tenant_id, plan_id, created_at DESC, id DESC);
CREATE INDEX security_test_job_version ON security_test_job (tenant_id, version_id, test_id);

ALTER TABLE security_test_job ENABLE ROW LEVEL SECURITY;
ALTER TABLE security_test_job FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON security_test_job
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
-- For the functions of the queue below (SchemaGuardTest).
CREATE POLICY owner_test_jobs ON security_test_job TO psc_owner USING (true) WITH CHECK (true);
CREATE TRIGGER security_test_job_no_delete BEFORE DELETE ON security_test_job
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE FUNCTION check_test_job() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'queued'
       OR NEW.requested_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
       OR NOT EXISTS (SELECT 1 FROM security_test_plan p
         JOIN security_test_plan_revision r ON r.tenant_id = p.tenant_id AND r.plan_id = p.id AND r.revision = p.revision
         JOIN security_test_authorization a ON a.tenant_id = p.tenant_id AND a.plan_id = p.id
           AND a.revision = p.revision AND a.plan_digest = r.digest
         JOIN assessment_version v ON v.tenant_id = p.tenant_id AND v.id = p.version_id AND v.immutable_at IS NULL
         JOIN security_tool s ON s.tool_id = NEW.tool_id AND s.enabled
         WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.plan_id AND p.version_id = NEW.version_id
           AND a.id = NEW.authorization_id AND a.status = 'approved' AND a.valid_until > now()
           AND is_testing_signatory(a.tenant_id, a.signed_by)
           AND now() >= r.not_before AND now() < r.not_after
           AND r.content::jsonb -> 'targets' ? NEW.target
           AND EXISTS (SELECT 1 FROM jsonb_array_elements(r.content::jsonb -> 'tests') AS t (test)
             WHERE t.test ->> 'testId' = NEW.test_id AND t.test ->> 'tool' = NEW.tool_id
               AND t.test ->> 'profileId' = NEW.profile_id)
           AND EXISTS (SELECT 1 FROM target_ownership_proof o WHERE o.tenant_id = p.tenant_id
             AND o.product_id = p.product_id AND o.target = NEW.target AND o.expires_at > now()))
       OR EXISTS (SELECT 1 FROM security_test_block b WHERE b.tenant_id = NEW.tenant_id
         AND b.version_id = NEW.version_id AND b.test_id = NEW.test_id AND b.ended_at IS NULL) THEN
      RAISE EXCEPTION 'psc:test_job_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.id, NEW.tenant_id, NEW.plan_id, NEW.version_id, NEW.authorization_id, NEW.test_id, NEW.requirement_ids,
      NEW.tool_id, NEW.profile_id, NEW.target, NEW.requested_by, NEW.created_at) IS DISTINCT FROM
     (OLD.id, OLD.tenant_id, OLD.plan_id, OLD.version_id, OLD.authorization_id, OLD.test_id, OLD.requirement_ids,
      OLD.tool_id, OLD.profile_id, OLD.target, OLD.requested_by, OLD.created_at)
     OR NOT ((OLD.status = 'queued' AND NEW.status IN ('running', 'failed', 'cancelled'))
          OR (OLD.status = 'running' AND NEW.status IN ('running', 'checking', 'failed', 'cancelled', 'blocked'))
          OR (OLD.status = 'checking' AND NEW.status IN ('completed', 'failed')))
     OR (OLD.lease IS NOT NULL AND (NEW.lease, NEW.started_at) IS DISTINCT FROM (OLD.lease, OLD.started_at))
     OR (OLD.result_sha256 IS NOT NULL AND (NEW.result_sha256, NEW.tested_at, NEW.tool_version, NEW.requests)
          IS DISTINCT FROM (OLD.result_sha256, OLD.tested_at, OLD.tool_version, OLD.requests))
     OR (NEW.result_sha256 IS NOT NULL AND NEW.status NOT IN ('checking', 'completed', 'failed'))
     OR (NEW.cancelled_by IS NOT NULL
          AND (NEW.status <> 'cancelled'
            OR NEW.cancelled_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid)) THEN
    RAISE EXCEPTION 'psc:test_job_invalid';
  END IF;
  -- A result counts only from a test that was still permitted when it was handed in.
  IF OLD.status = 'running' AND NEW.status = 'checking' AND NOT EXISTS (SELECT 1 FROM security_test_authorization a
      WHERE a.tenant_id = NEW.tenant_id AND a.id = NEW.authorization_id AND a.status = 'approved') THEN
    RAISE EXCEPTION 'psc:test_job_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER security_test_job_check BEFORE INSERT OR UPDATE ON security_test_job
  FOR EACH ROW EXECUTE FUNCTION check_test_job();

-- The end of a permission, whatever ended it, stops what runs under it. A test that is over keeps its result: it ran
-- while it was permitted.
CREATE FUNCTION cancel_test_jobs() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  UPDATE security_test_job j SET status = 'cancelled', error = 'permission_ended', cancelled_by = NEW.ended_by,
      finished_at = now()
    WHERE j.tenant_id = NEW.tenant_id AND j.authorization_id = NEW.id AND j.status IN ('queued', 'running');
  RETURN NULL;
END $$;
CREATE TRIGGER security_test_authorization_cancel AFTER UPDATE OF status ON security_test_authorization
  FOR EACH ROW WHEN (NEW.ended_at IS NOT NULL AND OLD.ended_at IS NULL) EXECUTE FUNCTION cancel_test_jobs();

-- Whoever may not sign any more: what they signed permits nothing either, also if they are named again.
CREATE FUNCTION end_signed_permissions() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  UPDATE security_test_authorization a SET status = 'revoked', ended_by = NEW.ended_by, ended_at = now()
    WHERE a.tenant_id = NEW.tenant_id AND a.signed_by = NEW.user_id AND a.status IN ('signed', 'approved');
  RETURN NULL;
END $$;
CREATE TRIGGER testing_signatory_end_permissions AFTER UPDATE OF ended_at ON testing_signatory
  FOR EACH ROW WHEN (NEW.ended_at IS NOT NULL AND OLD.ended_at IS NULL) EXECUTE FUNCTION end_signed_permissions();

-- ---------- The result becomes evidence ----------
ALTER TABLE evidence_upload ADD COLUMN test_job_id uuid;
-- As in V37; the result of a test is no signed document either.
CREATE OR REPLACE FUNCTION check_test_authorization() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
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
           AND u.collection_job_id IS NULL AND u.test_job_id IS NULL AND u.uploaded_by = NEW.signed_by
           AND u.stage = 'accepted' AND u.received_sha256 = NEW.document_sha256) THEN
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
ALTER TABLE evidence_upload ADD FOREIGN KEY (tenant_id, test_job_id) REFERENCES security_test_job (tenant_id, id);
ALTER TABLE evidence_upload ADD CONSTRAINT evidence_upload_one_origin
  CHECK (collection_job_id IS NULL OR test_job_id IS NULL);
CREATE UNIQUE INDEX evidence_upload_test_job ON evidence_upload (tenant_id, test_job_id) WHERE test_job_id IS NOT NULL;

-- As in V35, and the same for tests.
CREATE OR REPLACE FUNCTION check_evidence_upload_origin() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'UPDATE' THEN
    IF NEW.collection_job_id IS DISTINCT FROM OLD.collection_job_id OR NEW.test_job_id IS DISTINCT FROM OLD.test_job_id
       OR NEW.replaces_evidence_id IS DISTINCT FROM OLD.replaces_evidence_id THEN
      RAISE EXCEPTION 'psc:upload_identity_immutable';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.collection_job_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM evidence_collection_job j
      JOIN evidence_collection_plan p ON p.tenant_id = j.tenant_id AND p.id = j.plan_id
      WHERE j.tenant_id = NEW.tenant_id AND j.id = NEW.collection_job_id AND j.status = 'claimed'
        AND p.assessment_id = NEW.assessment_id AND j.requested_by = NEW.uploaded_by) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  IF NEW.test_job_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM security_test_job j
      WHERE j.tenant_id = NEW.tenant_id AND j.id = NEW.test_job_id AND j.status = 'running'
        AND j.version_id = NEW.version_id AND j.requested_by = NEW.uploaded_by) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  -- Evidence of an earlier version of the assessment stays as it was. What was collected or tested is replaced only
  -- by the same way of getting it, and a test only by the same test.
  IF NEW.replaces_evidence_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM evidence_record r
      JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id
        AND v.version_no = r.current_version_no
      JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
      WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.replaces_evidence_id
        AND r.assessment_id = NEW.assessment_id AND u.version_id = NEW.version_id
        AND CASE WHEN NEW.test_job_id IS NOT NULL THEN EXISTS (SELECT 1 FROM security_test_job o
                   JOIN security_test_job n ON n.tenant_id = o.tenant_id AND n.id = NEW.test_job_id
                     AND n.test_id = o.test_id AND n.target = o.target
                   WHERE o.tenant_id = u.tenant_id AND o.id = u.test_job_id)
                 WHEN NEW.collection_job_id IS NOT NULL THEN u.test_job_id IS NULL
                 ELSE v.collection_method <> 'automatic' END) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION check_evidence_version_origin() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_upload evidence_upload%ROWTYPE;
  v_job evidence_collection_job%ROWTYPE;
  v_test security_test_job%ROWTYPE;
BEGIN
  SELECT * INTO v_upload FROM evidence_upload u WHERE u.tenant_id = NEW.tenant_id AND u.id = NEW.upload_id;
  IF (v_upload.replaces_evidence_id IS NULL AND NEW.version_no <> 1)
     OR (v_upload.replaces_evidence_id IS NOT NULL AND NEW.evidence_id <> v_upload.replaces_evidence_id) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  IF v_upload.test_job_id IS NOT NULL THEN
    SELECT * INTO v_test FROM security_test_job j WHERE j.tenant_id = NEW.tenant_id AND j.id = v_upload.test_job_id;
    IF v_test.status IS DISTINCT FROM 'checking' OR NEW.collection_method <> 'automatic'
       OR NEW.trust_level <> 'T3_automated_scanner'
       OR v_test.result_sha256 IS DISTINCT FROM v_upload.received_sha256
       OR NEW.collected_by IS DISTINCT FROM v_test.requested_by THEN
      RAISE EXCEPTION 'psc:evidence_origin';
    END IF;
    RETURN NEW;
  END IF;
  IF v_upload.collection_job_id IS NULL THEN
    IF NEW.trust_level <> 'T2_manual_upload' OR NEW.collection_method <> 'manual_upload' THEN
      RAISE EXCEPTION 'psc:evidence_origin';
    END IF;
    RETURN NEW;
  END IF;
  SELECT * INTO v_job FROM evidence_collection_job j
    WHERE j.tenant_id = NEW.tenant_id AND j.id = v_upload.collection_job_id;
  IF v_job.status IS DISTINCT FROM 'checking' OR NEW.collection_method <> 'automatic'
     OR NEW.trust_level IS DISTINCT FROM v_job.trust_level
     OR v_job.result_sha256 IS DISTINCT FROM v_upload.received_sha256
     OR NEW.collected_by IS DISTINCT FROM v_job.requested_by THEN
    RAISE EXCEPTION 'psc:evidence_origin';
  END IF;
  RETURN NEW;
END $$;

-- Whatever ends the upload ends its job.
CREATE FUNCTION settle_test_job() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  UPDATE security_test_job j SET finished_at = now(),
      status = CASE WHEN NEW.stage = 'accepted' THEN 'completed' ELSE 'failed' END,
      evidence_id = CASE WHEN NEW.stage = 'accepted' THEN NEW.evidence_id END,
      error = CASE WHEN NEW.stage = 'accepted' THEN NULL
                   ELSE coalesce(NEW.rejection_reason, NEW.failure_reason, 'not_finished') END
    WHERE j.tenant_id = NEW.tenant_id AND j.id = NEW.test_job_id AND j.status = 'checking';
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_upload_settle_test AFTER UPDATE OF stage ON evidence_upload
  FOR EACH ROW WHEN (NEW.test_job_id IS NOT NULL AND NEW.stage IN ('accepted', 'rejected', 'failed'))
  EXECUTE FUNCTION settle_test_job();

-- The file of a job that failed before it arrived is not awaited any more.
CREATE FUNCTION drop_test_upload() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  UPDATE evidence_upload u SET stage = 'failed', failed_at = now(), failure_reason = NEW.error
    WHERE u.tenant_id = NEW.tenant_id AND u.test_job_id = NEW.id AND u.stage = 'created';
  RETURN NULL;
END $$;
CREATE TRIGGER security_test_job_drop_upload AFTER UPDATE OF status ON security_test_job
  FOR EACH ROW WHEN (OLD.status = 'checking' AND NEW.status = 'failed') EXECUTE FUNCTION drop_test_upload();

-- Whoever started the test or wrote its plan does not judge what it shows.
CREATE FUNCTION took_part_in_test(p_tenant uuid, p_evidence_version uuid, p_user uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM evidence_version v
    JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
    JOIN security_test_job j ON j.tenant_id = u.tenant_id AND j.id = u.test_job_id
    WHERE v.tenant_id = p_tenant AND v.id = p_evidence_version
      AND (j.requested_by = p_user OR EXISTS (SELECT 1 FROM security_test_plan_revision r
        WHERE r.tenant_id = j.tenant_id AND r.plan_id = j.plan_id AND r.author_id = p_user)))
$$;
CREATE FUNCTION check_test_evidence_judge() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_TABLE_NAME = 'evidence_reading' THEN
    IF took_part_in_test(NEW.tenant_id, NEW.evidence_version_id, NEW.recorded_by) THEN
      RAISE EXCEPTION 'psc:evidence_reading_own';
    END IF;
    -- "test" for the result of a test, and only for that.
    IF (NEW.procedure_types = ARRAY['test']) IS DISTINCT FROM (EXISTS (SELECT 1 FROM evidence_version v
          JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
          WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.evidence_version_id AND u.test_job_id IS NOT NULL))
       OR ('test' = ANY (NEW.procedure_types) AND cardinality(NEW.procedure_types) > 1) THEN
      RAISE EXCEPTION 'psc:evidence_reading_invalid';
    END IF;
  ELSIF EXISTS (SELECT 1 FROM evidence_mapping m WHERE m.tenant_id = NEW.tenant_id AND m.version_id = NEW.version_id
      AND m.requirement_id = NEW.requirement_id
      AND took_part_in_test(m.tenant_id, m.evidence_version_id, NEW.verified_by)) THEN
    RAISE EXCEPTION 'psc:verification_own';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_reading_test BEFORE INSERT ON evidence_reading
  FOR EACH ROW EXECUTE FUNCTION check_test_evidence_judge();
CREATE TRIGGER verification_record_test BEFORE INSERT ON verification_record
  FOR EACH ROW EXECUTE FUNCTION check_test_evidence_judge();

ALTER TABLE evidence_reading DROP CONSTRAINT evidence_reading_procedure_types_check,
  ADD CONSTRAINT evidence_reading_procedure_types_check CHECK (cardinality(procedure_types) >= 1
    AND procedure_types <@ ARRAY['document_review', 'configuration_evidence', 'test']);
ALTER TABLE scan_report DROP CONSTRAINT scan_report_format_check,
  ADD CONSTRAINT scan_report_format_check CHECK (format IN ('sarif', 'trivy', 'cyclonedx', 'security_test'));

-- ---------- The queue ----------
-- Hands a waiting job to the testing service for a minute; the service says again and again that it is alive. The
-- companies take turns, so that none waits behind all the jobs of another one.
CREATE FUNCTION claim_test_job() RETURNS TABLE (job_id uuid, job_lease uuid)
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  UPDATE security_test_job j SET status = 'running', lease = gen_random_uuid(), started_at = now(),
      lease_until = now() + interval '1 minute'
    WHERE j.id = (SELECT q.id FROM security_test_job q JOIN tenant t ON t.id = q.tenant_id
      WHERE q.status = 'queued' AND t.status = 'active'
      ORDER BY (SELECT max(s.started_at) FROM security_test_job s WHERE s.tenant_id = q.tenant_id) NULLS FIRST,
        q.created_at LIMIT 1 FOR UPDATE OF q SKIP LOCKED)
    RETURNING j.id, j.lease
$$;

-- After the result there is no lease any more to keep alive, but the report can be repeated for a while.
CREATE FUNCTION test_job_tenant(p_job uuid, p_lease uuid) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT j.tenant_id FROM security_test_job j JOIN tenant t ON t.id = j.tenant_id
   WHERE j.id = p_job AND j.lease = p_lease AND t.status = 'active'
     AND ((j.status = 'running' AND j.lease_until > now())
       OR (j.status = 'checking' AND j.tested_at > now() - interval '5 minutes'))
$$;

-- Jobs that were handed out and ended without a result: the service stops them. A signed job is valid for little more
-- than an hour, so three hours name every one that could still run. Numbers only, of every company.
CREATE FUNCTION withdrawn_test_jobs() RETURNS SETOF uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT j.id FROM security_test_job j LEFT JOIN tenant t ON t.id = j.tenant_id
   WHERE j.started_at > now() - interval '3 hours' AND j.result_sha256 IS NULL
     AND (j.finished_at IS NOT NULL OR t.status IS DISTINCT FROM 'active')
$$;

CREATE FUNCTION expire_test_jobs(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_count integer;
BEGIN
  UPDATE security_test_job j SET status = 'failed', finished_at = now(),
      error = CASE j.status WHEN 'queued' THEN 'service_not_running' WHEN 'running' THEN 'service_lost'
                ELSE 'not_received_in_time' END
    WHERE j.id IN (SELECT q.id FROM security_test_job q
      WHERE (q.status = 'running' AND q.lease_until < now())
         OR (q.status = 'queued' AND q.created_at < now() - interval '1 hour')
         OR (q.status = 'checking' AND q.tested_at < now() - interval '30 minutes' AND EXISTS (
              SELECT 1 FROM evidence_upload u WHERE u.tenant_id = q.tenant_id AND u.test_job_id = q.id
                AND u.stage = 'created'))
      ORDER BY q.created_at LIMIT least(greatest(p_batch, 1), 500) FOR UPDATE SKIP LOCKED);
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

REVOKE ALL ON FUNCTION claim_test_job(), test_job_tenant(uuid, uuid), withdrawn_test_jobs(), expire_test_jobs(integer),
  took_part_in_test(uuid, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION claim_test_job(), test_job_tenant(uuid, uuid), withdrawn_test_jobs(),
  expire_test_jobs(integer), took_part_in_test(uuid, uuid, uuid) TO psc_app;

-- ---------- Grants ----------
GRANT SELECT ON security_test_job TO psc_app;
GRANT INSERT (id, tenant_id, plan_id, version_id, authorization_id, test_id, requirement_ids, tool_id, profile_id,
  target, requested_by) ON security_test_job TO psc_app;
GRANT UPDATE (status, lease_until, tool_version, requests, result_sha256, evidence_id, error, cancelled_by, tested_at,
  finished_at) ON security_test_job TO psc_app;
GRANT INSERT (test_job_id) ON evidence_upload TO psc_app;
