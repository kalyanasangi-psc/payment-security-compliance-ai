-- Increment 1.3b: tamper-evident audit (ADR-0017 rev 3 and amendment 1).
-- Audited rows carry the transaction id and a salt, both always set by the database. Merkle batches
-- per tenant chain and for the platform chain are written by the psc_audit role and verified by
-- psc_audit_verifier; neither role gets any other access, and no owner policy is added.

-- ---------- Commitment columns (volatile defaults give existing rows their own values) ----------
ALTER TABLE audit_event ADD COLUMN salt uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE audit_event ADD COLUMN txid xid8 NOT NULL DEFAULT pg_current_xact_id();
ALTER TABLE platform_audit_event ADD COLUMN salt uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE platform_audit_event ADD COLUMN txid xid8 NOT NULL DEFAULT pg_current_xact_id();
ALTER TABLE requirement_status_history ADD COLUMN salt uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE requirement_status_history ADD COLUMN txid xid8 NOT NULL DEFAULT pg_current_xact_id();
ALTER TABLE lifecycle_history ADD COLUMN salt uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE lifecycle_history ADD COLUMN txid xid8 NOT NULL DEFAULT pg_current_xact_id();

-- Callers can neither choose a salt, place a row in an already anchored range, nor backdate the
-- row's own timestamp (review 1.3b L5): all three are set here.
CREATE FUNCTION stamp_audit_commitment() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  NEW.salt := gen_random_uuid();
  NEW.txid := pg_current_xact_id();
  IF TG_TABLE_NAME IN ('audit_event', 'platform_audit_event') THEN
    NEW.occurred_at := now();
  ELSE
    NEW.created_at := now();
  END IF;
  RETURN NEW;
END $$;

-- Timestamps are finite, so their canonical encoding (epoch microseconds) is injective (M1).
ALTER TABLE audit_event ADD CONSTRAINT audit_event_finite_time CHECK (isfinite(occurred_at));
ALTER TABLE platform_audit_event ADD CONSTRAINT platform_audit_event_finite_time CHECK (isfinite(occurred_at));
ALTER TABLE requirement_status_history ADD CONSTRAINT requirement_status_history_finite_time CHECK (isfinite(created_at));
ALTER TABLE lifecycle_history ADD CONSTRAINT lifecycle_history_finite_time CHECK (isfinite(created_at));

-- Defence in depth (L8): the history tables reject TRUNCATE like the audit tables.
CREATE TRIGGER requirement_status_history_no_truncate BEFORE TRUNCATE ON requirement_status_history
  FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();
CREATE TRIGGER lifecycle_history_no_truncate BEFORE TRUNCATE ON lifecycle_history
  FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();
CREATE TRIGGER audit_event_stamp BEFORE INSERT ON audit_event
  FOR EACH ROW EXECUTE FUNCTION stamp_audit_commitment();
CREATE TRIGGER platform_audit_event_stamp BEFORE INSERT ON platform_audit_event
  FOR EACH ROW EXECUTE FUNCTION stamp_audit_commitment();
CREATE TRIGGER requirement_status_history_stamp BEFORE INSERT ON requirement_status_history
  FOR EACH ROW EXECUTE FUNCTION stamp_audit_commitment();
CREATE TRIGGER lifecycle_history_stamp BEFORE INSERT ON lifecycle_history
  FOR EACH ROW EXECUTE FUNCTION stamp_audit_commitment();

CREATE INDEX audit_event_chain ON audit_event (tenant_id, txid);
CREATE INDEX platform_audit_event_chain ON platform_audit_event (txid);
CREATE INDEX requirement_status_history_chain ON requirement_status_history (tenant_id, txid);
CREATE INDEX lifecycle_history_chain ON lifecycle_history (tenant_id, txid);

-- ---------- Batches ----------
CREATE TABLE audit_batch (
  chain              text NOT NULL CHECK (chain = 'platform' OR chain ~ '^tenant:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
  tenant_id          uuid REFERENCES tenant (id),
  batch_no           bigint NOT NULL CHECK (batch_no >= 1),
  from_xid           xid8 NOT NULL,
  to_xid             xid8 NOT NULL,
  leaf_count         integer NOT NULL CHECK (leaf_count >= 1),
  merkle_root        text NOT NULL CHECK (merkle_root ~ '^[a-f0-9]{64}$'),
  prev_chained_root  text NOT NULL CHECK (prev_chained_root ~ '^[a-f0-9]{64}$'),
  chained_root       text NOT NULL CHECK (chained_root ~ '^[a-f0-9]{64}$'),
  algorithm          text NOT NULL CHECK (algorithm = 'psc-audit-v1'),
  anchor_key         text NOT NULL UNIQUE,
  created_at         timestamptz NOT NULL DEFAULT now(),
  anchored_at        timestamptz,
  PRIMARY KEY (chain, batch_no),
  CHECK (from_xid < to_xid),
  CHECK (coalesce((chain = 'platform') = (tenant_id IS NULL), false)),
  CHECK (coalesce(chain = 'platform' OR chain = 'tenant:' || tenant_id::text, false))
);

-- Batches are insert-only; anchored_at is set once.
CREATE FUNCTION check_audit_batch_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP <> 'UPDATE' OR OLD.anchored_at IS NOT NULL OR NEW.anchored_at IS NULL
     OR (to_jsonb(NEW) - 'anchored_at') <> (to_jsonb(OLD) - 'anchored_at') THEN
    RAISE EXCEPTION 'psc:audit_batch_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER audit_batch_change BEFORE UPDATE OR DELETE ON audit_batch
  FOR EACH ROW EXECUTE FUNCTION check_audit_batch_change();
-- The database sets a batch's creation time and anchoring state: the verifier's grace period for
-- fresh, unanchored batches cannot be stretched by the writer (re-review 2, issue 6).
CREATE FUNCTION stamp_audit_batch() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  NEW.created_at := now();
  NEW.anchored_at := NULL;
  RETURN NEW;
END $$;
CREATE TRIGGER audit_batch_stamp BEFORE INSERT ON audit_batch
  FOR EACH ROW EXECUTE FUNCTION stamp_audit_batch();
CREATE TRIGGER audit_batch_no_truncate BEFORE TRUNCATE ON audit_batch
  FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();

ALTER TABLE audit_batch ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_batch FORCE ROW LEVEL SECURITY;
-- A tenant may read its own chain later (no API yet); the platform chain is invisible to tenants.
CREATE POLICY tenant_isolation ON audit_batch
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY audit_batcher_read ON audit_batch FOR SELECT TO psc_audit USING (true);
CREATE POLICY audit_batcher_insert ON audit_batch FOR INSERT TO psc_audit WITH CHECK (true);
CREATE POLICY audit_batcher_anchor ON audit_batch FOR UPDATE TO psc_audit USING (true) WITH CHECK (true);
CREATE POLICY audit_verifier_read ON audit_batch FOR SELECT TO psc_audit_verifier USING (true);

-- ---------- Read access to the audited tables (RLS-protected ones need explicit policies) ----------
CREATE POLICY audit_reader ON audit_event FOR SELECT TO psc_audit, psc_audit_verifier USING (true);
CREATE POLICY audit_reader ON requirement_status_history FOR SELECT TO psc_audit, psc_audit_verifier USING (true);
CREATE POLICY audit_reader ON lifecycle_history FOR SELECT TO psc_audit, psc_audit_verifier USING (true);

GRANT SELECT ON audit_event, platform_audit_event, requirement_status_history, lifecycle_history
  TO psc_audit, psc_audit_verifier;
GRANT SELECT ON audit_batch TO psc_audit;
GRANT INSERT (chain, tenant_id, batch_no, from_xid, to_xid, leaf_count, merkle_root, prev_chained_root,
  chained_root, algorithm, anchor_key) ON audit_batch TO psc_audit;
GRANT UPDATE (anchored_at) ON audit_batch TO psc_audit;
GRANT SELECT ON audit_batch TO psc_audit_verifier, psc_app;
-- The batcher reports anchor conflicts in the platform audit trail (insert-only), and may insert
-- nothing else there (review 1.3b L6).
GRANT INSERT (action, outcome, details) ON platform_audit_event TO psc_audit;
CREATE FUNCTION restrict_audit_role_events() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF current_user = 'psc_audit' AND NEW.action <> 'anchorAuditBatch' THEN
    RAISE EXCEPTION 'psc:audit_role_event_not_allowed';
  END IF;
  -- Only the batcher reports anchor conflicts; no other role can forge or pre-empt them
  -- (re-review 2, issue 1).
  IF NEW.action = 'anchorAuditBatch' AND current_user <> 'psc_audit' THEN
    RAISE EXCEPTION 'psc:audit_role_event_not_allowed';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER platform_audit_event_audit_role BEFORE INSERT ON platform_audit_event
  FOR EACH ROW EXECUTE FUNCTION restrict_audit_role_events();
-- One conflict event per batch, also under concurrency; the index serves the existence check
-- (re-review N4).
CREATE UNIQUE INDEX platform_audit_event_anchor_conflict
  ON platform_audit_event ((details ->> 'chain'), (details ->> 'batchNo'), (details ->> 'reason'))
  WHERE action = 'anchorAuditBatch';
-- Tenant ids only, so each tenant's chain head is probed through its index (review 1.3b M4) and
-- the verifier can find tenants without a chain (H1).
GRANT SELECT (id) ON tenant TO psc_audit, psc_audit_verifier;
