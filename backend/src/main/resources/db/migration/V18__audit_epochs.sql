-- ADR-0017 amendment 2 (approved 2026-12-16, D-19), increment A1: chain epochs and server-set cut
-- times. Additive: existing batches stay in epoch 0 with their keys, anchors and roots unchanged.
-- No role may create an epoch yet; the restore role and procedure arrive in increment A2.
--
-- Rollback (only while no epoch exists, no epoch-1+ batch was written and no anchor-conflict event
-- carries an epoch member, or the V6 index cannot be rebuilt). Cut times of epoch-0 batches written
-- since V18 are lost by the rollback (they are not anchored in epoch 0):
--   ALTER TABLE audit_batch DROP CONSTRAINT audit_batch_restore_fk;
--   DROP TRIGGER audit_epoch_change ON audit_epoch; DROP TRIGGER audit_epoch_no_truncate ON audit_epoch;
--   DROP FUNCTION check_audit_epoch_change(); DROP TABLE audit_epoch;
--   ALTER TABLE audit_batch DROP CONSTRAINT audit_batch_anchor_key_epoch,
--     DROP CONSTRAINT audit_batch_cut_at_set, DROP CONSTRAINT audit_batch_number_bound;
--   ALTER TABLE audit_batch DROP CONSTRAINT audit_batch_pkey;
--   ALTER TABLE audit_batch ADD PRIMARY KEY (chain, batch_no);
--   ALTER TABLE audit_batch DROP COLUMN restore_id, DROP COLUMN cut_at, DROP COLUMN epoch;
--   restore stamp_audit_batch and platform_audit_event_anchor_conflict from V6;
--   DELETE FROM flyway_schema_history WHERE version = '18';

-- ---------- Epochs ----------
CREATE TABLE audit_epoch (
  epoch                bigint PRIMARY KEY CHECK (epoch BETWEEN 1 AND 9999),
  restore_id           uuid NOT NULL UNIQUE,
  record_body_key      text NOT NULL UNIQUE
                       CHECK (record_body_key = 'restores/' || restore_id::text || '/body.json'),
  record_body_sha256   text NOT NULL CHECK (record_body_sha256 ~ '^[a-f0-9]{64}$'),
  restore_point        timestamptz NOT NULL CHECK (isfinite(restore_point)),
  restore_event_time   timestamptz NOT NULL CHECK (isfinite(restore_event_time)),
  next_xid_at_restore  xid8 NOT NULL,
  tail_horizon         xid8 NOT NULL,
  target_cluster       text NOT NULL CHECK (target_cluster ~ '^[A-Za-z0-9:/._-]{1,255}$'),
  created_at           timestamptz NOT NULL DEFAULT now(),
  CHECK (tail_horizon = next_xid_at_restore),
  CHECK (restore_point <= restore_event_time)
);

-- Epochs are insert-only and strictly increasing; the database sets their creation time.
CREATE FUNCTION check_audit_epoch_change() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.epoch <= coalesce((SELECT max(epoch) FROM audit_epoch), 0) THEN
      RAISE EXCEPTION 'psc:audit_epoch_not_increasing';
    END IF;
    NEW.created_at := now();
    RETURN NEW;
  END IF;
  RAISE EXCEPTION 'psc:audit_epoch_immutable';
END $$;
CREATE TRIGGER audit_epoch_change BEFORE INSERT OR UPDATE OR DELETE ON audit_epoch
  FOR EACH ROW EXECUTE FUNCTION check_audit_epoch_change();
CREATE TRIGGER audit_epoch_no_truncate BEFORE TRUNCATE ON audit_epoch
  FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();

ALTER TABLE audit_epoch ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_epoch FORCE ROW LEVEL SECURITY;
CREATE POLICY audit_epoch_read ON audit_epoch FOR SELECT TO psc_audit, psc_audit_verifier USING (true);
GRANT SELECT ON audit_epoch TO psc_audit, psc_audit_verifier;
-- No role is granted INSERT here: epochs are declared only by the restore procedure (A2).

-- ---------- Batches ----------
ALTER TABLE audit_batch ADD COLUMN epoch bigint NOT NULL DEFAULT 0 CHECK (epoch BETWEEN 0 AND 9999);
ALTER TABLE audit_batch ADD COLUMN cut_at timestamptz CHECK (isfinite(cut_at));
ALTER TABLE audit_batch ADD COLUMN restore_id uuid;
ALTER TABLE audit_batch ADD CONSTRAINT audit_batch_restore_fk
  FOREIGN KEY (restore_id) REFERENCES audit_epoch (restore_id);
-- The key's 12-digit batch number (lpad would silently truncate beyond it).
ALTER TABLE audit_batch ADD CONSTRAINT audit_batch_number_bound CHECK (batch_no < 1000000000000);
ALTER TABLE audit_batch DROP CONSTRAINT audit_batch_pkey;
ALTER TABLE audit_batch ADD PRIMARY KEY (chain, epoch, batch_no);
-- A batch's key is fixed by its chain, epoch and number; epoch 0 keeps the amendment 1 form and an
-- `e0000/` key can never exist (amendment 2 point 1).
ALTER TABLE audit_batch ADD CONSTRAINT audit_batch_anchor_key_epoch CHECK (
  anchor_key = CASE WHEN epoch = 0
    THEN format('chains/%s/%s.json', chain, lpad(batch_no::text, 12, '0'))
    ELSE format('chains/%s/e%s/%s.json', chain, lpad(epoch::text, 4, '0'), lpad(batch_no::text, 12, '0'))
  END);
-- Batches cut before this migration carry no cut time (amendment 2 residual for epoch 0); every
-- new batch gets one from the server.
ALTER TABLE audit_batch ADD CONSTRAINT audit_batch_cut_at_set CHECK (
  cut_at IS NOT NULL OR (epoch = 0 AND restore_id IS NULL));

-- The database sets a batch's epoch, cut time and anchoring state (amendment 2 points 1-2): the
-- epoch is the newest declared one, the cut time is the start of the batcher's transaction (whose
-- first statement takes the horizon), and a transaction older than a few seconds is refused, so the
-- cut time always lies close to the insert. Only the batcher inserts batches: another role would
-- read audit_epoch through RLS without a policy and silently get epoch 0 (review A1 M4). Restore
-- inserts (A2) will be admitted for psc_audit_restore and copy both values from a verified anchor.
CREATE OR REPLACE FUNCTION stamp_audit_batch() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF session_user <> 'psc_audit' THEN
    RAISE EXCEPTION 'psc:audit_batch_role_not_allowed';
  END IF;
  IF clock_timestamp() - transaction_timestamp() > interval '10 seconds' THEN
    RAISE EXCEPTION 'psc:audit_batch_transaction_too_old';
  END IF;
  NEW.epoch := coalesce((SELECT max(epoch) FROM audit_epoch), 0);
  NEW.cut_at := transaction_timestamp();
  NEW.restore_id := NULL;
  NEW.created_at := now();
  NEW.anchored_at := NULL;
  RETURN NEW;
END $$;

-- ---------- Anchor-conflict events per epoch ----------
DROP INDEX platform_audit_event_anchor_conflict;
CREATE UNIQUE INDEX platform_audit_event_anchor_conflict
  ON platform_audit_event ((details ->> 'chain'), (coalesce(details ->> 'epoch', '0')),
    (details ->> 'batchNo'), (details ->> 'reason'))
  WHERE action = 'anchorAuditBatch';
