-- The sweep for stuck uploads (ADR-0010 amendment 10; FR-ING-09: originals and parser output are gone
-- within 24 hours of the upload's creation).
--
--   * 12 h after its creation an upload without an outcome is failed (fail_overdue_uploads). A late
--     pipeline message then finds a finished upload, which every stage already handles.
--   * 13 h after its creation every finished upload is due for one final deletion of its original and
--     parser output, whatever its outcome (claim_upload_cleanups, complete_upload_cleanup). The hour
--     between covers upload forms, valid for 15 minutes, that were issued just before the 12 hours.
--
-- Write paths enforced here, independently of the Java code:
--   * evidence_upload_cleanup has one row per upload, written by a trigger with the upload itself, so an
--     upload cannot be created without its deletion being owed. psc_app has no privilege on the table: it may
--     only call the functions.
--   * fail_overdue_uploads is the only cross-tenant writer of evidence_upload. It only turns an upload
--     without an outcome, older than 12 hours, into a failed one, and audits it in the upload's tenant. The
--     V11 triggers still apply to it.
--   * A deletion is recorded only for an upload that was handed out for deletion, which needs an outcome.
--   * Uploads of suspended tenants are included: the limit holds for them too.
--
-- Rollback (forward-only; a later migration would): drop the trigger, the five functions, the owner policy
-- on evidence_upload, its index and the table. Uploads already failed stay failed; nothing else changes.

CREATE TABLE evidence_upload_cleanup (
  upload_id        uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  uploaded_at      timestamptz NOT NULL,
  attempts         integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  last_attempt_at  timestamptz,
  cleaned_at       timestamptz,
  CHECK ((attempts = 0) = (last_attempt_at IS NULL)),
  CHECK (cleaned_at IS NULL OR attempts > 0),
  FOREIGN KEY (tenant_id, upload_id) REFERENCES evidence_upload (tenant_id, id)
);
CREATE INDEX evidence_upload_cleanup_open ON evidence_upload_cleanup (uploaded_at)
  WHERE cleaned_at IS NULL;
-- Finds overdue uploads without scanning finished ones.
CREATE INDEX evidence_upload_unfinished ON evidence_upload (created_at)
  WHERE stage IN ('created', 'received', 'scanned', 'parsed');

ALTER TABLE evidence_upload_cleanup ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence_upload_cleanup FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence_upload_cleanup
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
-- FORCE RLS binds the definers (owner) too. The table holds identifiers and times only, and only the functions
-- of this migration may touch it (SchemaGuardTest).
CREATE POLICY owner_upload_cleanups ON evidence_upload_cleanup TO psc_owner
  USING (true) WITH CHECK (true);
-- The owner already reads uploads (V11, owner_read_upload_tenant). It may only fail overdue ones.
CREATE POLICY owner_fail_overdue_uploads ON evidence_upload FOR UPDATE TO psc_owner
  USING (stage IN ('created', 'received', 'scanned', 'parsed')
         AND created_at <= now() - interval '12 hours')
  WITH CHECK (stage = 'failed' AND failed_at = now());

-- ---------- Every upload owes a deletion ----------
CREATE FUNCTION owe_upload_cleanup() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  INSERT INTO evidence_upload_cleanup (upload_id, tenant_id, uploaded_at)
    VALUES (NEW.id, NEW.tenant_id, NEW.created_at);
  RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION owe_upload_cleanup() FROM PUBLIC;
CREATE TRIGGER evidence_upload_owes_cleanup AFTER INSERT ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION owe_upload_cleanup();

-- Uploads from before this migration owe one too.
INSERT INTO evidence_upload_cleanup (upload_id, tenant_id, uploaded_at)
  SELECT u.id, u.tenant_id, u.created_at FROM evidence_upload u;

-- ---------- 12 h: no outcome yet ----------
CREATE FUNCTION fail_overdue_uploads(p_batch integer)
RETURNS TABLE (upload_id uuid, reason text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_reason text;
BEGIN
  FOR r IN
    -- SKIP LOCKED: several Core replicas, or a stage reporting right now, never block each other. An
    -- upload skipped here is taken by the next run if it still has no outcome.
    SELECT u.id, u.tenant_id, u.stage, u.created_at
    FROM evidence_upload u
    WHERE u.stage IN ('created', 'received', 'scanned', 'parsed')
      AND u.created_at <= now() - interval '12 hours'
    ORDER BY u.created_at
    LIMIT least(greatest(p_batch, 1), 1000)
    FOR UPDATE SKIP LOCKED
  LOOP
    v_reason := CASE r.stage WHEN 'created' THEN 'not_received_in_time'
                             ELSE 'not_finished_in_time' END;
    UPDATE evidence_upload u SET stage = 'failed', failed_at = now(), failure_reason = v_reason
      WHERE u.id = r.id AND u.tenant_id = r.tenant_id;
    -- Audited in the upload's tenant; salt, txid and occurred_at are stamped by the V6 trigger.
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'evidenceUploadFailed', 'success', 'evidence_upload', r.id::text,
        jsonb_build_object('reason', v_reason, 'stage', 'failed', 'lastStage', r.stage,
          'createdAt', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'raisedBy', 'system'));
    upload_id := r.id;
    reason := v_reason;
    RETURN NEXT;
  END LOOP;
END $$;
REVOKE ALL ON FUNCTION fail_overdue_uploads(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION fail_overdue_uploads(integer) TO psc_app;

-- ---------- 13 h: delete what is left ----------
-- Hands out uploads whose objects are due for deletion. One that is not confirmed is handed out again after 10
-- minutes. Never tried ones come first, then the longest untried, so failing ones do not block the others.
CREATE FUNCTION claim_upload_cleanups(p_batch integer)
RETURNS TABLE (upload_id uuid, object_key text)
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  WITH due AS (
    SELECT c.upload_id, u.object_key
    FROM evidence_upload_cleanup c
    JOIN evidence_upload u ON u.tenant_id = c.tenant_id AND u.id = c.upload_id
    WHERE c.cleaned_at IS NULL
      AND c.uploaded_at <= now() - interval '13 hours'
      AND (c.last_attempt_at IS NULL OR c.last_attempt_at <= now() - interval '10 minutes')
      AND u.stage IN ('accepted', 'rejected', 'failed')
    ORDER BY c.last_attempt_at NULLS FIRST, c.uploaded_at
    LIMIT least(greatest(p_batch, 1), 100)
    FOR UPDATE OF c SKIP LOCKED
  )
  UPDATE evidence_upload_cleanup c SET attempts = c.attempts + 1, last_attempt_at = now()
    FROM due WHERE c.upload_id = due.upload_id
    RETURNING due.upload_id, due.object_key
$$;
REVOKE ALL ON FUNCTION claim_upload_cleanups(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION claim_upload_cleanups(integer) TO psc_app;

-- Records that an upload's objects are deleted, audited in its tenant with the certificate that reported it.
-- Answers 'cleaned', 'unchanged' (already recorded), or a refusal code.
CREATE FUNCTION complete_upload_cleanup(p_upload uuid, p_certificate_sha256 text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  c evidence_upload_cleanup%ROWTYPE;
BEGIN
  IF p_certificate_sha256 IS NULL OR p_certificate_sha256 !~ '^[0-9a-f]{64}$' THEN
    RAISE EXCEPTION 'psc:invalid_certificate_fingerprint';
  END IF;
  SELECT * INTO c FROM evidence_upload_cleanup e WHERE e.upload_id = p_upload FOR UPDATE;
  IF NOT FOUND THEN
    RETURN 'UNKNOWN_UPLOAD';
  ELSIF c.cleaned_at IS NOT NULL THEN
    RETURN 'unchanged';
  ELSIF c.attempts = 0 THEN
    RETURN 'CLEANUP_NOT_CLAIMED';
  END IF;
  UPDATE evidence_upload_cleanup e SET cleaned_at = now() WHERE e.upload_id = p_upload;
  INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
    VALUES (c.tenant_id, NULL, 'evidenceUploadCleaned', 'success', 'evidence_upload', p_upload::text,
      jsonb_build_object('identity', 'sweeper', 'certificateSha256', p_certificate_sha256,
        'attempts', c.attempts));
  RETURN 'cleaned';
END $$;
REVOKE ALL ON FUNCTION complete_upload_cleanup(uuid, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION complete_upload_cleanup(uuid, text) TO psc_app;

-- ---------- Alarm D-13 ----------
-- Aggregates only: how many deletions are due, and the age of the oldest upload not yet cleaned (0 if none).
CREATE FUNCTION evidence_cleanup_backlog()
RETURNS TABLE (due bigint, oldest_age_seconds double precision)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT count(*) FILTER (WHERE c.uploaded_at <= now() - interval '13 hours'),
    coalesce(extract(epoch FROM now() - min(c.uploaded_at)), 0)::double precision
  FROM evidence_upload_cleanup c WHERE c.cleaned_at IS NULL
$$;
REVOKE ALL ON FUNCTION evidence_cleanup_backlog() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION evidence_cleanup_backlog() TO psc_app;
