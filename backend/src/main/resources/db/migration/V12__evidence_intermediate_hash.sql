-- Increment 1.5c: bind the parser's output to the DLP stage's input (security review of the
-- originalSha256 change, Medium). The parser reports the SHA-256 of the intermediate object it wrote
-- with `parsed`; Core records it here and accepts only a DLP report whose input hash equals it.
-- Core compares reported hashes and never sees the bytes: this detects intermediate content changed
-- between stages when the stages are honest; a compromised parser or DLP host stays the TM-07
-- residual.
--
-- Write rules, consistent with V11's stage rules:
--   * a new upload has no intermediate hash;
--   * it is written only with the scanned -> parsed transition, and that transition needs it;
--   * once written it never changes (terminal rows never change at all, V11);
--   * acceptance is bound to it here too, not only in the intake (security review L1): an upload
--     without it is never accepted, and an evidence version records exactly it as
--     provenance.pipeline.intermediateSha256 (the DLP stage's reported input hash).
-- Uploads parsed before this migration have none; they cannot be accepted (the intake answers
-- INTERMEDIATE_HASH_MISSING) but can still be rejected at DLP or failed. Local and test data only.

ALTER TABLE evidence_upload
  ADD COLUMN intermediate_sha256 text CHECK (intermediate_sha256 ~ '^[a-f0-9]{64}$');
ALTER TABLE evidence_upload ADD CONSTRAINT evidence_upload_intermediate_with_parse
  CHECK (intermediate_sha256 IS NULL OR parsed_at IS NOT NULL);

CREATE FUNCTION check_evidence_upload_intermediate() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.intermediate_sha256 IS NOT NULL THEN
      RAISE EXCEPTION 'psc:upload_stage_order';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.intermediate_sha256 IS DISTINCT FROM OLD.intermediate_sha256
     AND NOT (OLD.stage = 'scanned' AND NEW.stage = 'parsed' AND OLD.intermediate_sha256 IS NULL) THEN
    RAISE EXCEPTION 'psc:upload_stage_order';
  END IF;
  IF OLD.stage = 'scanned' AND NEW.stage = 'parsed' AND NEW.intermediate_sha256 IS NULL THEN
    RAISE EXCEPTION 'psc:upload_stage_order';
  END IF;
  IF OLD.stage = 'parsed' AND NEW.stage = 'accepted' AND OLD.intermediate_sha256 IS NULL THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;
-- Fires after V11's evidence_upload_change (triggers on one event run in name order), so stage
-- order, terminal rows and identity are refused first with V11's reasons.
CREATE TRIGGER evidence_upload_intermediate BEFORE INSERT OR UPDATE ON evidence_upload
  FOR EACH ROW EXECUTE FUNCTION check_evidence_upload_intermediate();

-- A version made from an upload records that upload's intermediate hash as the DLP stage's input.
CREATE FUNCTION check_evidence_version_intermediate() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_intermediate text;
BEGIN
  SELECT u.intermediate_sha256 INTO v_intermediate FROM evidence_upload u
    WHERE u.tenant_id = NEW.tenant_id AND u.id = NEW.upload_id;
  IF v_intermediate IS NULL
     OR NEW.provenance #>> '{pipeline,intermediateSha256}' IS DISTINCT FROM v_intermediate THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_version_intermediate BEFORE INSERT ON evidence_version
  FOR EACH ROW EXECUTE FUNCTION check_evidence_version_intermediate();

-- psc_app writes the new column with the parse stage (column-level grant, as in V11).
GRANT UPDATE (intermediate_sha256) ON evidence_upload TO psc_app;
