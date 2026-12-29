-- Milestone M6, part 1: connections to a customer's systems, automatic collection of evidence, and new versions
-- of evidence (FR-COL-01/02/08, ADR-0023 amendment 2, ADR-0010 amendment 19). Adds tables, columns and triggers;
-- nothing existing changes, so the earlier program runs with it. It cannot create collected evidence, but reads it.
--
-- Enforced here, independently of the Java code:
--   * A connection belongs to one environment and keeps its secret only while it is not revoked. Provider, address,
--     resource and creator never change.
--   * Trust above a manual upload and the method "automatic" exist only for an upload that belongs to a collection
--     job of the same tenant, whose reported checksum is the checksum of the file that arrived.
--   * A connection runs one job at a time. A job moves only forward and ends once; whatever ends its upload ends
--     the job too.
--   * Three failures in a row pause a connection, which is announced.
--   * An upload that replaces evidence makes the next version of exactly that evidence, in the same version of the
--     assessment; a file cannot replace what was collected.
--   * Whoever created the connection or ever set what it collects cannot record what its evidence shows, like the
--     person who had it collected.
--   * A conclusion keeps which versions of the evidence it was made on.
--   * The collector learns a job's tenant only through collection_job_tenant, and only while it holds the job.
--
-- Rollback (forward-only; a later migration would): set every schedule to 'manual', then drop the triggers, functions,
-- columns and tables of this file. Collected evidence versions stay and name their source in their provenance.

-- ---------- Connections ----------
CREATE TABLE connection (
  id              uuid PRIMARY KEY,
  tenant_id       uuid NOT NULL REFERENCES tenant (id),
  product_id      uuid NOT NULL,
  environment_id  uuid NOT NULL,
  name            text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  provider        text NOT NULL CHECK (provider ~ '^[a-z][a-z0-9_]{0,31}$'),
  base_url        text NOT NULL CHECK (length(base_url) BETWEEN 8 AND 300),
  -- The repository or job folder; no address and no secret.
  resource        text NOT NULL CHECK (length(resource) BETWEEN 1 AND 200),
  -- A practice server of this machine: its data is invented.
  practice        boolean NOT NULL,
  -- Encrypted by Core (EnvelopeEncryptor); gone as soon as the connection is revoked.
  secret          bytea CHECK (octet_length(secret) BETWEEN 1 AND 16384),
  status          text NOT NULL DEFAULT 'pending_verification'
                    CHECK (status IN ('pending_verification', 'verified', 'failed', 'revoked')),
  paused          boolean NOT NULL DEFAULT false,
  failures        integer NOT NULL DEFAULT 0 CHECK (failures >= 0),
  last_error      text CHECK (last_error ~ '^[a-z][a-z0-9_]{0,63}$'),
  verified_at     timestamptz,
  created_by      uuid NOT NULL REFERENCES app_user (id),
  created_at      timestamptz NOT NULL DEFAULT now(),
  row_version     bigint NOT NULL DEFAULT 1,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, product_id) REFERENCES product (tenant_id, id),
  FOREIGN KEY (tenant_id, environment_id) REFERENCES environment (tenant_id, id),
  CHECK ((status = 'revoked') = (secret IS NULL)),
  CHECK (status <> 'verified' OR verified_at IS NOT NULL)
);
CREATE INDEX connection_product ON connection (tenant_id, product_id, created_at);

-- What is collected for which assessment, and how often.
CREATE TABLE evidence_collection_plan (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  connection_id    uuid NOT NULL,
  assessment_id    uuid NOT NULL,
  capability       text NOT NULL CHECK (capability ~ '^[a-z][a-z0-9_]{0,31}\.[a-z][a-z0-9_]{0,63}$'),
  requirement_ids  text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 50),
  schedule         text NOT NULL DEFAULT 'manual' CHECK (schedule IN ('manual', 'daily', 'weekly')),
  next_due_at      timestamptz,
  active           boolean NOT NULL DEFAULT true,
  -- The evidence of the last success; the next one becomes its next version.
  evidence_id      uuid,
  -- Answers for what the plan collects: the person who set it up or last changed it.
  created_by       uuid NOT NULL REFERENCES app_user (id),
  -- Everybody who ever did (kept by a trigger); none of them judges the evidence.
  planners         uuid[] NOT NULL DEFAULT '{}',
  created_at       timestamptz NOT NULL DEFAULT now(),
  row_version      bigint NOT NULL DEFAULT 1,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, connection_id) REFERENCES connection (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id),
  CHECK ((schedule <> 'manual' AND active) = (next_due_at IS NOT NULL))
);
CREATE UNIQUE INDEX evidence_collection_plan_one ON evidence_collection_plan
  (tenant_id, connection_id, assessment_id, capability) WHERE active;
CREATE INDEX evidence_collection_plan_due ON evidence_collection_plan (next_due_at) WHERE next_due_at IS NOT NULL;

CREATE TABLE evidence_collection_job (
  id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  tenant_id          uuid NOT NULL REFERENCES tenant (id),
  connection_id      uuid NOT NULL,
  -- Null for the check of a connection.
  plan_id            uuid,
  -- The person who asked, or who set up the schedule.
  requested_by       uuid NOT NULL REFERENCES app_user (id),
  scheduled          boolean NOT NULL DEFAULT false,
  status             text NOT NULL DEFAULT 'queued'
                       CHECK (status IN ('queued', 'claimed', 'checking', 'succeeded', 'failed')),
  lease              uuid,
  lease_until        timestamptz,
  trust_level        text CHECK (trust_level IN ('T3_automated_scanner', 'T4_direct_system_api')),
  collector_version  text CHECK (length(collector_version) BETWEEN 1 AND 64),
  result_sha256      text CHECK (result_sha256 ~ '^[a-f0-9]{64}$'),
  -- Parts that could not be read; never a statement that something is missing at the source.
  not_read           integer CHECK (not_read >= 0),
  -- A scheduled run that found the same as before: no new version, and the answers stay.
  unchanged          boolean NOT NULL DEFAULT false,
  error              text CHECK (error ~ '^[a-z][a-z0-9_]{0,63}$'),
  created_at         timestamptz NOT NULL DEFAULT now(),
  finished_at        timestamptz,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, connection_id) REFERENCES connection (tenant_id, id),
  FOREIGN KEY (tenant_id, plan_id) REFERENCES evidence_collection_plan (tenant_id, id),
  CHECK ((lease IS NULL) = (lease_until IS NULL)),
  -- A job that was never claimed can still end.
  CHECK (status <> 'queued' OR lease IS NULL),
  CHECK (status NOT IN ('claimed', 'checking') OR lease IS NOT NULL),
  CHECK ((status IN ('succeeded', 'failed')) = (finished_at IS NOT NULL)),
  CHECK ((status = 'failed') = (error IS NOT NULL)),
  CHECK (status <> 'checking' OR (plan_id IS NOT NULL AND result_sha256 IS NOT NULL AND trust_level IS NOT NULL))
);
CREATE UNIQUE INDEX evidence_collection_job_one ON evidence_collection_job (tenant_id, connection_id)
  WHERE status IN ('queued', 'claimed', 'checking');
CREATE INDEX evidence_collection_job_queue ON evidence_collection_job (created_at)
  WHERE status IN ('queued', 'claimed');
CREATE INDEX evidence_collection_job_recent ON evidence_collection_job (tenant_id, lease_until);
CREATE INDEX evidence_collection_job_list ON evidence_collection_job (tenant_id, connection_id, created_at DESC, id DESC);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['connection', 'evidence_collection_plan', 'evidence_collection_job'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;
-- For the four functions below (SchemaGuardTest); none of them reads a secret.
CREATE POLICY owner_connections ON connection TO psc_owner USING (true) WITH CHECK (true);
CREATE POLICY owner_collection_plans ON evidence_collection_plan TO psc_owner USING (true) WITH CHECK (true);
CREATE POLICY owner_collection_jobs ON evidence_collection_job TO psc_owner USING (true) WITH CHECK (true);

CREATE FUNCTION check_connection_insert() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NEW.status <> 'pending_verification' OR NOT EXISTS (SELECT 1 FROM environment e
      WHERE e.tenant_id = NEW.tenant_id AND e.id = NEW.environment_id AND e.product_id = NEW.product_id) THEN
    RAISE EXCEPTION 'psc:connection_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER connection_insert BEFORE INSERT ON connection
  FOR EACH ROW EXECUTE FUNCTION check_connection_insert();

CREATE FUNCTION check_connection_change() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF (NEW.id, NEW.tenant_id, NEW.product_id, NEW.environment_id, NEW.name, NEW.provider, NEW.base_url, NEW.resource,
      NEW.practice, NEW.created_by, NEW.created_at) IS DISTINCT FROM
     (OLD.id, OLD.tenant_id, OLD.product_id, OLD.environment_id, OLD.name, OLD.provider, OLD.base_url, OLD.resource,
      OLD.practice, OLD.created_by, OLD.created_at)
     OR OLD.status = 'revoked'
     OR (NEW.secret IS NOT NULL AND NEW.secret IS DISTINCT FROM OLD.secret) THEN
    RAISE EXCEPTION 'psc:connection_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER connection_change BEFORE UPDATE ON connection
  FOR EACH ROW EXECUTE FUNCTION check_connection_change();

CREATE FUNCTION check_collection_plan() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'UPDATE' THEN
    IF (NEW.id, NEW.tenant_id, NEW.connection_id, NEW.assessment_id, NEW.capability, NEW.created_at) IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.connection_id, OLD.assessment_id, OLD.capability, OLD.created_at)
       OR (NOT OLD.active AND NEW.active) THEN
      RAISE EXCEPTION 'psc:collection_plan_invalid';
    END IF;
    NEW.planners := CASE WHEN NEW.created_by = ANY (OLD.planners) THEN OLD.planners
                         ELSE array_append(OLD.planners, NEW.created_by) END;
  ELSE
    NEW.planners := ARRAY[NEW.created_by];
  END IF;
  -- The assessment is about the environment the connection belongs to.
  IF NEW.active AND NOT EXISTS (SELECT 1 FROM connection c
      JOIN assessment a ON a.tenant_id = c.tenant_id AND a.environment_id = c.environment_id
      WHERE c.tenant_id = NEW.tenant_id AND c.id = NEW.connection_id AND c.status <> 'revoked'
        AND a.id = NEW.assessment_id) THEN
    RAISE EXCEPTION 'psc:collection_plan_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_collection_plan_check BEFORE INSERT OR UPDATE ON evidence_collection_plan
  FOR EACH ROW EXECUTE FUNCTION check_collection_plan();

CREATE FUNCTION check_collection_job() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'queued' OR (NEW.plan_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM evidence_collection_plan p
        WHERE p.tenant_id = NEW.tenant_id AND p.id = NEW.plan_id AND p.connection_id = NEW.connection_id
          AND p.active)) THEN
      RAISE EXCEPTION 'psc:collection_job_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.id, NEW.tenant_id, NEW.connection_id, NEW.plan_id, NEW.requested_by, NEW.scheduled, NEW.created_at)
       IS DISTINCT FROM
     (OLD.id, OLD.tenant_id, OLD.connection_id, OLD.plan_id, OLD.requested_by, OLD.scheduled, OLD.created_at)
     OR NOT ((OLD.status = 'queued' AND NEW.status IN ('claimed', 'failed'))
          OR (OLD.status = 'claimed' AND NEW.status IN ('claimed', 'checking', 'failed'))
          OR (OLD.status = 'claimed' AND NEW.status = 'succeeded'
              AND (NEW.plan_id IS NULL OR (NEW.unchanged AND NEW.scheduled)))
          OR (OLD.status = 'checking' AND NEW.status IN ('succeeded', 'failed')))
     OR (OLD.lease IS NOT NULL AND NEW.lease IS DISTINCT FROM OLD.lease)
     OR (OLD.result_sha256 IS NOT NULL AND NEW.result_sha256 IS DISTINCT FROM OLD.result_sha256)
     OR (OLD.trust_level IS NOT NULL AND NEW.trust_level IS DISTINCT FROM OLD.trust_level) THEN
    RAISE EXCEPTION 'psc:collection_job_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_collection_job_check BEFORE INSERT OR UPDATE ON evidence_collection_job
  FOR EACH ROW EXECUTE FUNCTION check_collection_job();

-- The state of the connection follows from how its jobs end, whoever ends them.
CREATE FUNCTION settle_connection() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE
  v_paused boolean;
  -- Our own trouble is no reason to pause a customer's connection.
  v_counts integer := CASE WHEN NEW.error IN ('collector_not_running', 'collector_lost', 'upload_failed',
    'not_finished', 'not_received_in_time', 'not_finished_in_time') THEN 0 ELSE 1 END;
BEGIN
  -- The file of a run that failed before it arrived is not awaited any more.
  IF NEW.status = 'failed' AND OLD.status = 'checking' THEN
    UPDATE evidence_upload u SET stage = 'failed', failed_at = now(), failure_reason = NEW.error
      WHERE u.tenant_id = NEW.tenant_id AND u.collection_job_id = NEW.id AND u.stage = 'created';
  END IF;
  IF NEW.status = 'succeeded' THEN
    UPDATE connection c SET failures = 0, last_error = NULL, row_version = c.row_version + 1,
        status = 'verified', verified_at = coalesce(c.verified_at, now())
      WHERE c.tenant_id = NEW.tenant_id AND c.id = NEW.connection_id AND c.status <> 'revoked';
  ELSIF NEW.error NOT IN ('assessment_closed', 'access_ended', 'requirement_not_assessed', 'connection_revoked',
      'quota_reached', 'plan_ended') THEN
    UPDATE connection c SET failures = c.failures + v_counts, last_error = NEW.error, row_version = c.row_version + 1,
        status = CASE WHEN NEW.plan_id IS NULL AND c.status = 'pending_verification' THEN 'failed' ELSE c.status END,
        paused = c.paused OR c.failures + v_counts >= 3
      WHERE c.tenant_id = NEW.tenant_id AND c.id = NEW.connection_id AND c.status <> 'revoked'
      RETURNING c.failures = 3 AND v_counts = 1 INTO v_paused;
    IF v_paused THEN
      PERFORM announce_event(NEW.tenant_id, 'connection.paused', 'connection', NEW.connection_id, '[]'::jsonb);
    END IF;
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_collection_job_settle AFTER UPDATE OF status ON evidence_collection_job
  FOR EACH ROW WHEN (NEW.status <> OLD.status AND NEW.status IN ('succeeded', 'failed'))
  EXECUTE FUNCTION settle_connection();

CREATE TRIGGER connection_no_delete BEFORE DELETE ON connection
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_collection_plan_no_delete BEFORE DELETE ON evidence_collection_plan
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_collection_job_no_delete BEFORE DELETE ON evidence_collection_job
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- ---------- Where an upload comes from, and what it replaces ----------
ALTER TABLE evidence_upload ADD COLUMN collection_job_id uuid;
ALTER TABLE evidence_upload ADD COLUMN replaces_evidence_id uuid;
ALTER TABLE evidence_upload ADD FOREIGN KEY (tenant_id, collection_job_id)
  REFERENCES evidence_collection_job (tenant_id, id);
ALTER TABLE evidence_upload ADD FOREIGN KEY (tenant_id, replaces_evidence_id)
  REFERENCES evidence_record (tenant_id, id);
CREATE UNIQUE INDEX evidence_upload_collection_job ON evidence_upload (tenant_id, collection_job_id)
  WHERE collection_job_id IS NOT NULL;

CREATE FUNCTION check_evidence_upload_origin() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'UPDATE' THEN
    IF NEW.collection_job_id IS DISTINCT FROM OLD.collection_job_id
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
  -- Evidence of an earlier version of the assessment stays as it was.
  IF NEW.replaces_evidence_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM evidence_record r
      JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id
        AND v.version_no = r.current_version_no
      JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
      WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.replaces_evidence_id
        AND r.assessment_id = NEW.assessment_id AND u.version_id = NEW.version_id
        AND (NEW.collection_job_id IS NOT NULL OR v.collection_method <> 'automatic')) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_upload_origin BEFORE INSERT OR UPDATE ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION check_evidence_upload_origin();

CREATE FUNCTION check_evidence_version_origin() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE
  v_upload evidence_upload%ROWTYPE;
  v_job evidence_collection_job%ROWTYPE;
BEGIN
  SELECT * INTO v_upload FROM evidence_upload u WHERE u.tenant_id = NEW.tenant_id AND u.id = NEW.upload_id;
  IF (v_upload.replaces_evidence_id IS NULL AND NEW.version_no <> 1)
     OR (v_upload.replaces_evidence_id IS NOT NULL AND NEW.evidence_id <> v_upload.replaces_evidence_id) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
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
CREATE TRIGGER evidence_version_origin BEFORE INSERT ON evidence_version
  FOR EACH ROW EXECUTE FUNCTION check_evidence_version_origin();

-- Whatever ends the upload ends its job.
CREATE FUNCTION settle_collection_job() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  UPDATE evidence_collection_job j SET finished_at = now(),
      status = CASE WHEN NEW.stage = 'accepted' THEN 'succeeded' ELSE 'failed' END,
      error = CASE WHEN NEW.stage = 'accepted' THEN NULL
                   ELSE coalesce(NEW.rejection_reason, NEW.failure_reason, 'not_finished') END
    WHERE j.tenant_id = NEW.tenant_id AND j.id = NEW.collection_job_id AND j.status IN ('claimed', 'checking');
  IF NEW.stage = 'accepted' THEN
    UPDATE evidence_collection_plan p SET evidence_id = NEW.evidence_id, row_version = p.row_version + 1
      FROM evidence_collection_job j
      WHERE j.tenant_id = NEW.tenant_id AND j.id = NEW.collection_job_id
        AND p.tenant_id = NEW.tenant_id AND p.id = j.plan_id;
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_upload_settle_job AFTER UPDATE OF stage ON evidence_upload
  FOR EACH ROW WHEN (NEW.collection_job_id IS NOT NULL AND NEW.stage IN ('accepted', 'rejected', 'failed'))
  EXECUTE FUNCTION settle_collection_job();

-- Whoever gave the access does not judge what came through it.
CREATE FUNCTION check_evidence_reading_connection() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM evidence_version v
      JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
      JOIN evidence_collection_job j ON j.tenant_id = u.tenant_id AND j.id = u.collection_job_id
      JOIN connection c ON c.tenant_id = j.tenant_id AND c.id = j.connection_id
      JOIN evidence_collection_plan p ON p.tenant_id = j.tenant_id AND p.id = j.plan_id
      WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.evidence_version_id
        AND (c.created_by = NEW.recorded_by OR NEW.recorded_by = ANY (p.planners))) THEN
    RAISE EXCEPTION 'psc:evidence_reading_own';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_reading_connection BEFORE INSERT ON evidence_reading
  FOR EACH ROW EXECUTE FUNCTION check_evidence_reading_connection();

-- ---------- What a conclusion was made on ----------
-- The evidence versions that counted when it was made. Null: made before this migration, when evidence had one version.
ALTER TABLE status_proposal ADD COLUMN evidence_versions uuid[];
CREATE FUNCTION note_evidence_versions() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  NEW.evidence_versions := ARRAY(SELECT v.id FROM evidence_mapping m
    JOIN evidence_version v ON v.tenant_id = m.tenant_id AND v.id = m.evidence_version_id
    JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id
      AND r.current_version_no = v.version_no
    WHERE m.tenant_id = NEW.tenant_id AND m.version_id = NEW.version_id AND m.requirement_id = NEW.requirement_id
    ORDER BY v.id);
  RETURN NEW;
END $$;
CREATE TRIGGER status_proposal_evidence BEFORE INSERT ON status_proposal
  FOR EACH ROW WHEN (NEW.dimension = 'finding') EXECUTE FUNCTION note_evidence_versions();

-- ---------- The queue ----------
-- Queues what is due. A connection that is busy, paused or not checked is left for the next time.
CREATE FUNCTION queue_due_collections(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_count integer := 0;
BEGIN
  FOR r IN
    SELECT p.id, p.tenant_id, p.connection_id, p.created_by, p.schedule FROM evidence_collection_plan p
      JOIN connection c ON c.tenant_id = p.tenant_id AND c.id = p.connection_id
        AND c.status = 'verified' AND NOT c.paused
      JOIN tenant t ON t.id = p.tenant_id AND t.status = 'active'
    WHERE p.next_due_at <= now() AND NOT EXISTS (SELECT 1 FROM evidence_collection_job j
      WHERE j.tenant_id = p.tenant_id AND j.connection_id = p.connection_id
        AND j.status IN ('queued', 'claimed', 'checking'))
      AND (SELECT count(*) FROM evidence_collection_job j WHERE j.tenant_id = p.tenant_id
        AND j.connection_id = p.connection_id AND j.created_at > now() - interval '1 hour') < 10
    ORDER BY p.next_due_at LIMIT least(greatest(p_batch, 1), 500)
    FOR UPDATE OF p SKIP LOCKED
  LOOP
    INSERT INTO evidence_collection_job (tenant_id, connection_id, plan_id, requested_by, scheduled)
      VALUES (r.tenant_id, r.connection_id, r.id, r.created_by, true) ON CONFLICT DO NOTHING;
    IF FOUND THEN
      UPDATE evidence_collection_plan p SET next_due_at = now()
          + CASE r.schedule WHEN 'daily' THEN interval '1 day' ELSE interval '7 days' END
        WHERE p.tenant_id = r.tenant_id AND p.id = r.id;
      v_count := v_count + 1;
    END IF;
  END LOOP;
  RETURN v_count;
END $$;

-- Hands a waiting job to a collector for five minutes: of the tenant that had the fewest runs in the last hour, so
-- that nobody's many or slow jobs hold up the others, the oldest. Returns no tenant and nothing about the job.
CREATE FUNCTION claim_collection_job() RETURNS TABLE (job_id uuid, job_lease uuid)
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  UPDATE evidence_collection_job j SET status = 'claimed', lease = gen_random_uuid(),
      lease_until = now() + interval '5 minutes'
    WHERE j.id = (SELECT q.id FROM evidence_collection_job q JOIN tenant t ON t.id = q.tenant_id
      WHERE q.status = 'queued' AND t.status = 'active'
      ORDER BY (SELECT count(*) FROM evidence_collection_job x WHERE x.tenant_id = q.tenant_id
          AND x.lease_until > now() - interval '55 minutes'), q.created_at
      LIMIT 1 FOR UPDATE OF q SKIP LOCKED)
    RETURNING j.id, j.lease
$$;

CREATE FUNCTION collection_job_tenant(p_job uuid, p_lease uuid) RETURNS uuid
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT j.tenant_id FROM evidence_collection_job j JOIN tenant t ON t.id = j.tenant_id
   WHERE j.id = p_job AND j.lease = p_lease AND j.lease_until > now() AND t.status = 'active'
$$;

-- A collector that disappeared, also before it sent its file, or a job nobody took for an hour. A job whose file
-- arrived ends with the check of the file.
CREATE FUNCTION expire_collection_jobs(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_count integer;
BEGIN
  UPDATE evidence_collection_job j SET status = 'failed', finished_at = now(),
      error = CASE WHEN j.status = 'queued' THEN 'collector_not_running' ELSE 'collector_lost' END
    WHERE j.id IN (SELECT q.id FROM evidence_collection_job q
      WHERE (q.status = 'claimed' AND q.lease_until < now())
         OR (q.status = 'queued' AND q.created_at < now() - interval '1 hour')
         OR (q.status = 'checking' AND q.lease_until < now() - interval '30 minutes' AND EXISTS (
              SELECT 1 FROM evidence_upload u WHERE u.tenant_id = q.tenant_id AND u.collection_job_id = q.id
                AND u.stage = 'created'))
      ORDER BY q.created_at LIMIT least(greatest(p_batch, 1), 500) FOR UPDATE SKIP LOCKED);
  GET DIAGNOSTICS v_count = ROW_COUNT;
  RETURN v_count;
END $$;

REVOKE ALL ON FUNCTION queue_due_collections(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION claim_collection_job() FROM PUBLIC;
REVOKE ALL ON FUNCTION collection_job_tenant(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION expire_collection_jobs(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION queue_due_collections(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION claim_collection_job() TO psc_app;
GRANT EXECUTE ON FUNCTION collection_job_tenant(uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION expire_collection_jobs(integer) TO psc_app;

-- ---------- Grants ----------
GRANT SELECT ON connection, evidence_collection_plan, evidence_collection_job TO psc_app;
GRANT INSERT (id, tenant_id, product_id, environment_id, name, provider, base_url, resource, practice, secret,
  created_by) ON connection TO psc_app;
GRANT UPDATE (secret, status, paused, failures, last_error, verified_at, row_version) ON connection TO psc_app;
GRANT INSERT (id, tenant_id, connection_id, assessment_id, capability, requirement_ids, schedule, next_due_at,
  created_by) ON evidence_collection_plan TO psc_app;
GRANT UPDATE (requirement_ids, schedule, next_due_at, active, evidence_id, created_by, row_version)
  ON evidence_collection_plan TO psc_app;
GRANT INSERT (id, tenant_id, connection_id, plan_id, requested_by) ON evidence_collection_job TO psc_app;
GRANT UPDATE (status, trust_level, collector_version, result_sha256, not_read, unchanged, error, finished_at)
  ON evidence_collection_job TO psc_app;
GRANT INSERT (collection_job_id, replaces_evidence_id) ON evidence_upload TO psc_app;

-- ---------- Notices ----------
ALTER TABLE notification DROP CONSTRAINT notification_kind_check,
  ADD CONSTRAINT notification_kind_check CHECK (kind IN ('review_waiting', 'review_decided', 'evidence_requested',
    'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon', 'overdue',
    'key_suspended', 'recovery_requested', 'limit_near', 'limit_reached', 'connection_paused')),
  DROP CONSTRAINT notification_subject_kind_check,
  ADD CONSTRAINT notification_subject_kind_check CHECK (subject_kind IN ('review_task', 'evidence_request',
    'evidence_upload', 'remediation', 'agent_run', 'webauthn_credential', 'recovery_request', 'quota',
    'connection'));
ALTER TABLE notification_preference DROP CONSTRAINT notification_preference_kind_check,
  ADD CONSTRAINT notification_preference_kind_check CHECK (kind IN ('review_waiting', 'review_decided',
    'evidence_requested', 'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon',
    'overdue', 'limit_near', 'limit_reached', 'connection_paused'));
