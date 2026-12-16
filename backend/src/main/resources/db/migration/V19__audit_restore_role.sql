-- ADR-0017 amendment 2 (approved 2026-12-16, D-19), increment A2: the restore procedure's role.
-- psc_audit_restore (created by IaC; locally by db/init/00-roles.sql) reads the audit data, inserts
-- recovered batches of the current epoch copied from verified anchors, and declares an epoch only
-- through declare_audit_epoch, which also writes the declareAuditEpoch platform event.
--
-- Rollback (only while no epoch was declared and no batch carries a restore_id):
--   DROP FUNCTION declare_audit_epoch(bigint, uuid, text, text, timestamptz, timestamptz, xid8, xid8, text);
--   DROP TRIGGER audit_restore_anchored ON audit_batch; DROP FUNCTION check_audit_restore_anchored();
--   DROP POLICY audit_epoch_declare_read ON audit_epoch; DROP POLICY audit_batch_declare_read ON audit_batch;
--   DROP POLICY audit_restore_read ON audit_batch; DROP POLICY audit_restore_insert ON audit_batch;
--   DROP POLICY audit_restore_anchor ON audit_batch; DROP POLICY audit_epoch_restore_read ON audit_epoch;
--   DROP POLICY audit_epoch_declare ON audit_epoch; DROP POLICY audit_restore_reader ON audit_event;
--   DROP POLICY audit_restore_reader ON requirement_status_history; DROP POLICY audit_restore_reader ON lifecycle_history;
--   REVOKE ALL ON audit_batch, audit_epoch, audit_event, platform_audit_event, requirement_status_history,
--     lifecycle_history, tenant FROM psc_audit_restore;
--   restore stamp_audit_batch from V18, restrict_audit_role_events from V6, and the V18 constraints
--   audit_batch_restore_fk and audit_batch_cut_at_set;
--   DELETE FROM flyway_schema_history WHERE version = '19';

-- ---------- Read access ----------
GRANT SELECT ON audit_event, platform_audit_event, requirement_status_history, lifecycle_history
  TO psc_audit_restore;
CREATE POLICY audit_restore_reader ON audit_event FOR SELECT TO psc_audit_restore USING (true);
CREATE POLICY audit_restore_reader ON requirement_status_history FOR SELECT TO psc_audit_restore USING (true);
CREATE POLICY audit_restore_reader ON lifecycle_history FOR SELECT TO psc_audit_restore USING (true);
GRANT SELECT (id) ON tenant TO psc_audit_restore;
GRANT SELECT ON audit_batch, audit_epoch TO psc_audit_restore;
CREATE POLICY audit_restore_read ON audit_batch FOR SELECT TO psc_audit_restore USING (true);
CREATE POLICY audit_epoch_restore_read ON audit_epoch FOR SELECT TO psc_audit_restore USING (true);

-- ---------- Recovered batches (amendment 2 point 9) ----------
-- Only rows tagged with a restore id; the trigger below also requires the current epoch, an
-- undeclared restore id, a range below the horizon and contiguity with the chain's head, and the
-- deferred trigger requires the row to be anchored in the same transaction (review A2a H1).
CREATE POLICY audit_restore_insert ON audit_batch FOR INSERT TO psc_audit_restore
  WITH CHECK (restore_id IS NOT NULL);
CREATE POLICY audit_restore_anchor ON audit_batch FOR UPDATE TO psc_audit_restore
  USING (restore_id IS NOT NULL) WITH CHECK (restore_id IS NOT NULL);
GRANT INSERT (chain, tenant_id, epoch, batch_no, from_xid, to_xid, leaf_count, merkle_root,
  prev_chained_root, chained_root, algorithm, anchor_key, cut_at, restore_id) ON audit_batch
  TO psc_audit_restore;
GRANT UPDATE (anchored_at) ON audit_batch TO psc_audit_restore;

-- The epoch row is declared after recovery (procedure step 8), so a recovered row's restore id
-- cannot reference it while the procedure runs; the verifier checks the link (A2b) instead.
ALTER TABLE audit_batch DROP CONSTRAINT audit_batch_restore_fk;
-- Epoch-0 anchors carry no cut time, so epoch-0 recovered rows have none either.
ALTER TABLE audit_batch DROP CONSTRAINT audit_batch_cut_at_set;
ALTER TABLE audit_batch ADD CONSTRAINT audit_batch_cut_at_set CHECK (cut_at IS NOT NULL OR epoch = 0);

-- psc_audit batches as in V18; psc_audit_restore inserts recovered rows of the current epoch with
-- the epoch and cut time copied from the verified anchor (amendment 2 point 1); nobody else.
CREATE OR REPLACE FUNCTION stamp_audit_batch() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_no bigint;
  v_from xid8;
  v_prev text;
  v_body text;
BEGIN
  IF session_user = 'psc_audit_restore' THEN
    IF NEW.restore_id IS NULL THEN
      RAISE EXCEPTION 'psc:audit_restore_id_required';
    END IF;
    -- Recovery precedes the declaration: a declared restore id never gains rows.
    IF EXISTS (SELECT 1 FROM audit_epoch WHERE restore_id = NEW.restore_id) THEN
      RAISE EXCEPTION 'psc:audit_restore_already_declared';
    END IF;
    IF NEW.epoch IS DISTINCT FROM coalesce((SELECT max(epoch) FROM audit_epoch), 0) THEN
      RAISE EXCEPTION 'psc:audit_restore_epoch_not_current';
    END IF;
    IF NEW.epoch > 0 AND NEW.cut_at IS NULL THEN
      RAISE EXCEPTION 'psc:audit_restore_cut_at_required';
    END IF;
    -- Only xids every transaction has finished with (amendment 2 point 9: to_xid <= X0).
    IF NEW.to_xid > pg_snapshot_xmin(pg_current_snapshot()) OR NEW.from_xid > NEW.to_xid THEN
      RAISE EXCEPTION 'psc:audit_restore_beyond_horizon';
    END IF;
    -- Contiguous with the chain's head; a new epoch's first batch chains from the epoch link
    -- (point 15): SHA-256("psc-audit-epoch-v1" || prev root || L(chain) || epoch || body sha).
    SELECT b.batch_no + 1, b.to_xid, b.chained_root INTO v_no, v_from, v_prev
      FROM audit_batch b WHERE b.chain = NEW.chain AND b.epoch = NEW.epoch
      ORDER BY b.batch_no DESC LIMIT 1;
    IF NOT FOUND THEN
      v_no := 1;
      v_from := '0'::xid8;
      v_prev := repeat('0', 64);
      IF NEW.epoch > 0 THEN
        SELECT b.to_xid, b.chained_root INTO v_from, v_prev
          FROM audit_batch b WHERE b.chain = NEW.chain AND b.epoch < NEW.epoch
          ORDER BY b.epoch DESC, b.batch_no DESC LIMIT 1;
        IF NOT FOUND THEN
          v_from := '0'::xid8;
          v_prev := repeat('0', 64);
        END IF;
        SELECT e.record_body_sha256 INTO v_body FROM audit_epoch e WHERE e.epoch = NEW.epoch;
        v_prev := encode(sha256(convert_to('psc-audit-epoch-v1', 'UTF8') || decode(v_prev, 'hex')
            || int4send(octet_length(convert_to(NEW.chain, 'UTF8'))) || convert_to(NEW.chain, 'UTF8')
            || int8send(NEW.epoch) || decode(v_body, 'hex')), 'hex');
      END IF;
    END IF;
    IF NEW.batch_no <> v_no OR NEW.from_xid <> v_from OR NEW.prev_chained_root <> v_prev THEN
      RAISE EXCEPTION 'psc:audit_restore_not_contiguous';
    END IF;
    NEW.created_at := now();
    NEW.anchored_at := NULL;
    RETURN NEW;
  END IF;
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

-- A recovered row must be anchored (anchored_at set after the anchor is compared) before its
-- transaction commits, so the batcher never anchors or builds on an unchecked restore row.
CREATE FUNCTION check_audit_restore_anchored() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM audit_batch WHERE chain = NEW.chain AND epoch = NEW.epoch
      AND batch_no = NEW.batch_no AND anchored_at IS NULL) THEN
    RAISE EXCEPTION 'psc:audit_restore_unanchored';
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER audit_restore_anchored AFTER INSERT ON audit_batch
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.restore_id IS NOT NULL)
  EXECUTE FUNCTION check_audit_restore_anchored();

-- ---------- Declaring an epoch (amendment 2 point 8, step 8) ----------
-- The definer (the migration owner) may insert an epoch only while called by psc_audit_restore;
-- connecting as the owner directly gives no insert right (session_user differs).
CREATE POLICY audit_epoch_declare ON audit_epoch FOR INSERT TO CURRENT_USER
  WITH CHECK (session_user = 'psc_audit_restore');
-- Under FORCE RLS the definer sees no rows without these, and the V18 "strictly increasing"
-- check and the checks below would read an empty table (review A2a, found while fixing M7).
CREATE POLICY audit_epoch_declare_read ON audit_epoch FOR SELECT TO CURRENT_USER
  USING (session_user = 'psc_audit_restore');
CREATE POLICY audit_batch_declare_read ON audit_batch FOR SELECT TO CURRENT_USER
  USING (session_user = 'psc_audit_restore');

CREATE FUNCTION declare_audit_epoch(
    p_epoch bigint, p_restore_id uuid, p_body_key text, p_body_sha256 text,
    p_restore_point timestamptz, p_restore_event_time timestamptz,
    p_next_xid xid8, p_tail_horizon xid8, p_target_cluster text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path = psc, pg_temp AS $$
BEGIN
  IF session_user <> 'psc_audit_restore' THEN
    RAISE EXCEPTION 'psc:audit_epoch_declare_not_allowed';
  END IF;
  -- Bounded numbering: one call cannot exhaust the epoch space (review A2a M7).
  IF p_epoch > coalesce((SELECT max(epoch) FROM audit_epoch), 0) + 100 THEN
    RAISE EXCEPTION 'psc:audit_epoch_jump_too_large';
  END IF;
  -- X0 lies at or below every running transaction's xid, and no batch of the current epoch reaches
  -- beyond it (the batcher ran after step 1: review A2a M1, M7).
  IF p_next_xid > pg_snapshot_xmin(pg_current_snapshot()) THEN
    RAISE EXCEPTION 'psc:audit_epoch_next_xid_ahead';
  END IF;
  IF EXISTS (SELECT 1 FROM audit_batch WHERE to_xid > p_next_xid) THEN
    RAISE EXCEPTION 'psc:audit_epoch_batches_beyond_restore';
  END IF;
  INSERT INTO audit_epoch (epoch, restore_id, record_body_key, record_body_sha256, restore_point,
      restore_event_time, next_xid_at_restore, tail_horizon, target_cluster)
    VALUES (p_epoch, p_restore_id, p_body_key, p_body_sha256, p_restore_point, p_restore_event_time,
      p_next_xid, p_tail_horizon, p_target_cluster);
  INSERT INTO platform_audit_event (action, outcome, details)
    VALUES ('declareAuditEpoch', 'success', jsonb_build_object('epoch', p_epoch,
      'restoreId', p_restore_id, 'recordBodySha256', p_body_sha256));
END $$;
REVOKE ALL ON FUNCTION declare_audit_epoch(bigint, uuid, text, text, timestamptz, timestamptz, xid8, xid8, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION declare_audit_epoch(bigint, uuid, text, text, timestamptz, timestamptz, xid8, xid8, text)
  TO psc_audit_restore;

-- ---------- Platform events reserved to the audit roles ----------
-- session_user identifies the login role even inside a definer function (review A1 L7);
-- declareAuditEpoch is written only by declare_audit_epoch (current_user differs from
-- session_user there), anchorAuditBatch only by the batcher.
CREATE OR REPLACE FUNCTION restrict_audit_role_events() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF session_user = 'psc_audit' AND NEW.action <> 'anchorAuditBatch' THEN
    RAISE EXCEPTION 'psc:audit_role_event_not_allowed';
  END IF;
  IF NEW.action = 'anchorAuditBatch' AND session_user <> 'psc_audit' THEN
    RAISE EXCEPTION 'psc:audit_role_event_not_allowed';
  END IF;
  IF session_user = 'psc_audit_restore'
      AND (NEW.action <> 'declareAuditEpoch' OR current_user = session_user) THEN
    RAISE EXCEPTION 'psc:audit_role_event_not_allowed';
  END IF;
  IF NEW.action = 'declareAuditEpoch'
      AND (session_user <> 'psc_audit_restore' OR current_user = session_user) THEN
    RAISE EXCEPTION 'psc:audit_role_event_not_allowed';
  END IF;
  RETURN NEW;
END $$;
