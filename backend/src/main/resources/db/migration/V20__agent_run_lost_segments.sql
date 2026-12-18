-- ADR-0003 amendment 2 (D-20), increment R1 (V20): a run whose AI worker was lost can be resumed.
-- An acknowledged segment that passes its deadline ends interrupted ('segment_lost') instead of
-- failed, the AI service is owed a segment-scoped stop instead of a cancel, and the initiator may
-- resume once the stop is confirmed. Core turns this on with psc.agent-run.resume-lost-segments;
-- until then expire_agent_runs is called with p_resumable = false and fails runs exactly as before.
--
-- Write path enforced here, independently of the Java code:
--   * New agent_run columns are written only by the trigger below or by the owner definers:
--       end_reason              NULL while running; 'reported' (set by the trigger) when a segment
--                               ends interrupted through complete_run; 'segment_lost' only by the
--                               owner definers (psc_app has no column privilege on it).
--       segments_lost           0..2, never decreases; +1 only with a 'segment_lost' end.
--       interrupted_at          set by the trigger with every running -> interrupted.
--       segment_acknowledged_at set (by psc_app, column grant) only while running, once per
--                               segment; reset by the trigger on resume.
--     Interrupted rows written before V20 keep end_reason NULL, read as 'reported'.
--   * Queue rows (agent_run_pending_cancel) gain kind ('cancel' | 'stop'), segment_no (stops only)
--     and generation (a fence that changes whenever a row is upgraded). A stop is inserted only by
--     the owner, for a run that ended 'segment_lost' in the same transaction (trigger). psc_app
--     loses its V17 INSERT: it queues cancels only through queue_agent_run_cancel.
--   * Owner policies on agent_run are widened only for the definers below: read running runs, runs
--     that ended failed or cancelled in the current transaction, and interrupted 'segment_lost'
--     runs; update running runs and interrupted 'segment_lost' runs into interrupted
--     'segment_lost' or failed. Historical runs stay invisible to every owner definer.
--   * System definers (no tenant context; the scheduled sweep): expire_agent_runs,
--     end_lost_agent_runs, claim_agent_run_cancels, settle_agent_run_cancels. Tenant-bound definers
--     (customer requests; bind app.tenant_id and filter on it): queue_agent_run_cancel,
--     check_agent_run_stop, return_agent_run_to_lost. Every definer locks agent_run before
--     agent_run_pending_cancel (no deadlock between a customer's cancel and the sweep).
--   * STOP_PENDING is enforced here too (security review R1 M2): the trigger refuses a resume while
--     any queue row exists for the run, and the expiry's queue inserts replace a stale row instead
--     of failing the whole cross-tenant batch.
--   * Deviation from ADR-0003 am. 2 point 1 (recorded there): the acknowledgement is written by
--     psc_app through a one-column grant, checked by the trigger (running, same segment, once,
--     value forced to now()), instead of an ack_agent_run_segment definer.
--
-- Rollback (forward-only; a later migration would): call expire_agent_runs(n, false) only (the
-- default), fail any interrupted 'segment_lost' run through end_lost_agent_runs semantics, then drop
-- the new functions, restore the V15 policies and V16/V17 functions, and drop the new columns.

-- ---------- agent_run ----------
ALTER TABLE agent_run
  ADD COLUMN end_reason text CHECK (end_reason IN ('segment_lost', 'reported')),
  ADD COLUMN segments_lost smallint NOT NULL DEFAULT 0 CHECK (segments_lost BETWEEN 0 AND 2),
  ADD COLUMN interrupted_at timestamptz,
  ADD COLUMN segment_acknowledged_at timestamptz,
  -- Why the segment the current one resumed ended (set by the trigger on resume): only a resume of
  -- a lost segment may be returned to lost when it meets the old worker (review R1 M1).
  ADD COLUMN resumed_from text CHECK (resumed_from IN ('segment_lost', 'reported')),
  ADD CONSTRAINT agent_run_end_reason_ended CHECK (end_reason IS NULL OR status <> 'running');

CREATE FUNCTION check_agent_run_lost() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    NEW.end_reason := NULL;
    NEW.segments_lost := 0;
    NEW.interrupted_at := NULL;
    NEW.segment_acknowledged_at := NULL;
    NEW.resumed_from := NULL;
    RETURN NEW;
  END IF;
  IF OLD.status = 'running' AND NEW.status = 'interrupted' THEN
    IF NEW.end_reason = 'segment_lost' AND NEW.segments_lost = OLD.segments_lost THEN
      -- A resume of a lost segment met the old worker (return_agent_run_to_lost): back to lost
      -- with the original loss time (the 7-day clock does not restart) and no loss counted.
      IF OLD.resumed_from IS DISTINCT FROM 'segment_lost' OR OLD.interrupted_at IS NULL
         OR OLD.segment_acknowledged_at IS NOT NULL THEN
        RAISE EXCEPTION 'psc:agent_run_lost_state';
      END IF;
      NEW.interrupted_at := OLD.interrupted_at;
      RETURN NEW;
    END IF;
    NEW.end_reason := coalesce(NEW.end_reason, 'reported');
    IF NEW.end_reason = 'segment_lost' THEN
      IF NEW.segments_lost <> OLD.segments_lost + 1 THEN
        RAISE EXCEPTION 'psc:agent_run_lost_state';
      END IF;
    ELSIF NEW.segments_lost <> OLD.segments_lost THEN
      RAISE EXCEPTION 'psc:agent_run_lost_state';
    END IF;
    NEW.interrupted_at := now();
  ELSIF OLD.status = 'interrupted' AND NEW.status = 'running' THEN
    IF NEW.segments_lost <> OLD.segments_lost THEN
      RAISE EXCEPTION 'psc:agent_run_lost_state';
    END IF;
    -- Never while the previous segment is still owed a stop (or the run a cancel): the database
    -- enforces STOP_PENDING, not only Core's code (review R1 M2). Tenant-bound check (the caller's
    -- tenant context).
    IF check_agent_run_stop(NEW.id) THEN
      RAISE EXCEPTION 'psc:agent_run_stop_pending';
    END IF;
    -- A new segment: nothing of the previous one's end or acknowledgement carries over; the loss
    -- time stays while running, for a return to lost.
    NEW.resumed_from := coalesce(OLD.end_reason, 'reported');
    NEW.end_reason := NULL;
    NEW.segment_acknowledged_at := NULL;
    RETURN NEW;
  ELSIF NEW.end_reason IS DISTINCT FROM OLD.end_reason
     OR NEW.segments_lost <> OLD.segments_lost
     OR NEW.interrupted_at IS DISTINCT FROM OLD.interrupted_at
     OR NEW.resumed_from IS DISTINCT FROM OLD.resumed_from THEN
    RAISE EXCEPTION 'psc:agent_run_lost_state';
  END IF;
  IF NEW.segment_acknowledged_at IS DISTINCT FROM OLD.segment_acknowledged_at THEN
    IF NOT (OLD.segment_acknowledged_at IS NULL AND OLD.status = 'running'
            AND NEW.status = 'running' AND NEW.segment_no = OLD.segment_no) THEN
      RAISE EXCEPTION 'psc:agent_run_ack_state';
    END IF;
    NEW.segment_acknowledged_at := now();
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_lost BEFORE INSERT OR UPDATE ON agent_run
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_lost();

GRANT UPDATE (segment_acknowledged_at) ON agent_run TO psc_app;

-- Owner policies (V15), widened only as described above.
DROP POLICY owner_read_running_runs ON agent_run;
DROP POLICY owner_fail_running_runs ON agent_run;
CREATE POLICY owner_read_running_runs ON agent_run FOR SELECT TO psc_owner
  USING (status = 'running'
    OR (status = 'failed' AND ended_at = now())
    OR (status = 'interrupted' AND end_reason = 'segment_lost'));
CREATE POLICY owner_fail_running_runs ON agent_run FOR UPDATE TO psc_owner
  USING (status = 'running' OR (status = 'interrupted' AND end_reason = 'segment_lost'))
  WITH CHECK ((status = 'failed' AND ended_at IS NOT NULL)
    OR (status = 'interrupted' AND end_reason = 'segment_lost'));

CREATE INDEX agent_run_lost ON agent_run (interrupted_at)
  WHERE status = 'interrupted' AND end_reason = 'segment_lost';

-- ---------- agent_run_pending_cancel ----------
ALTER TABLE agent_run_pending_cancel
  ADD COLUMN kind text NOT NULL DEFAULT 'cancel' CHECK (kind IN ('cancel', 'stop')),
  ADD COLUMN segment_no integer CHECK (segment_no >= 1),
  ADD COLUMN generation uuid NOT NULL DEFAULT gen_random_uuid(),
  ADD CONSTRAINT agent_run_pending_cancel_stop_segment
    CHECK ((kind = 'stop') = (segment_no IS NOT NULL));

REVOKE INSERT ON agent_run_pending_cancel FROM psc_app;

CREATE OR REPLACE FUNCTION check_agent_run_pending_cancel_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.kind = 'stop' THEN
    -- Only the owner (the expiry definer) queues a stop, for the segment it has just lost.
    IF current_user <> 'psc_owner' OR NEW.segment_no IS NULL OR NOT EXISTS (
        SELECT 1 FROM agent_run a WHERE a.tenant_id = NEW.tenant_id AND a.id = NEW.run_id
          AND a.thread_id = NEW.thread_id AND a.status = 'interrupted'
          AND a.end_reason = 'segment_lost' AND a.interrupted_at = now()
          AND a.segment_no = NEW.segment_no) THEN
      RAISE EXCEPTION 'psc:agent_run_stop_not_lost';
    END IF;
  ELSE
    NEW.kind := 'cancel';
    NEW.segment_no := NULL;
    IF NOT EXISTS (SELECT 1 FROM agent_run a WHERE a.tenant_id = NEW.tenant_id AND a.id = NEW.run_id
        AND a.thread_id = NEW.thread_id AND a.status IN ('failed', 'cancelled')
        AND a.ended_at > now() - interval '10 minutes') THEN
      RAISE EXCEPTION 'psc:agent_run_cancel_not_ended';
    END IF;
  END IF;
  NEW.attempts := 1;
  NEW.next_attempt_at := now() + interval '2 minutes';
  NEW.created_at := now();
  NEW.generation := gen_random_uuid();
  RETURN NEW;
END $$;

-- ---------- System definers (the scheduled sweep; no tenant context) ----------
DROP FUNCTION expire_agent_runs(integer);
CREATE FUNCTION expire_agent_runs(p_batch integer, p_resumable boolean)
RETURNS TABLE (run_id uuid, thread_id uuid, kind text, segment_no integer, generation uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_gen uuid;
BEGIN
  FOR r IN
    SELECT a.id, a.tenant_id, a.thread_id, a.segment_no, a.segment_ends_at, a.segments_lost,
      a.segment_acknowledged_at
    FROM agent_run a
    WHERE a.status = 'running' AND a.segment_ends_at < now()
    ORDER BY a.segment_ends_at
    LIMIT least(greatest(p_batch, 1), 1000)
    FOR UPDATE SKIP LOCKED
  LOOP
    IF p_resumable AND r.segment_acknowledged_at IS NOT NULL AND r.segments_lost < 2 THEN
      -- A lost, acknowledged segment: resumable; the old segment is owed a stop (ADR-0003 am. 2).
      UPDATE agent_run a SET status = 'interrupted', end_reason = 'segment_lost',
          segments_lost = a.segments_lost + 1, row_version = a.row_version + 1
        WHERE a.id = r.id AND a.tenant_id = r.tenant_id AND a.status = 'running';
      IF NOT FOUND THEN
        CONTINUE;
      END IF;
      INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
        VALUES (r.tenant_id, NULL, 'agentRunExpired', 'success', 'agent_run', r.id::text,
          jsonb_build_object('reason', 'segment_deadline', 'threadId', r.thread_id::text,
            'segmentNo', r.segment_no,
            'segmentEndsAt', to_char(r.segment_ends_at AT TIME ZONE 'UTC',
              'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
            'endReason', 'segment_lost', 'runInterrupted', 'true',
            'segmentsLost', r.segments_lost + 1, 'raisedBy', 'system'));
      -- A stale row (which the resume trigger should have prevented) is replaced, never allowed to
      -- fail the whole cross-tenant batch (review R1 M2).
      INSERT INTO agent_run_pending_cancel AS q (run_id, tenant_id, thread_id, kind, segment_no)
        VALUES (r.id, r.tenant_id, r.thread_id, 'stop', r.segment_no)
        ON CONFLICT ON CONSTRAINT agent_run_pending_cancel_pkey DO UPDATE SET kind = 'stop', segment_no = EXCLUDED.segment_no,
          attempts = 1, created_at = now(), next_attempt_at = now() + interval '2 minutes',
          generation = gen_random_uuid()
        RETURNING q.generation INTO v_gen;
      run_id := r.id;
      thread_id := r.thread_id;
      kind := 'stop';
      segment_no := r.segment_no;
      generation := v_gen;
      RETURN NEXT;
      CONTINUE;
    END IF;
    UPDATE agent_run a SET status = 'failed', ended_at = now(), row_version = a.row_version + 1
      WHERE a.id = r.id AND a.tenant_id = r.tenant_id AND a.status = 'running';
    IF NOT FOUND THEN
      CONTINUE;
    END IF;
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'agentRunExpired', 'success', 'agent_run', r.id::text,
        jsonb_build_object('reason', 'segment_deadline', 'threadId', r.thread_id::text,
          'segmentNo', r.segment_no,
          'segmentEndsAt', to_char(r.segment_ends_at AT TIME ZONE 'UTC',
            'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'runFailed', 'true', 'segmentsLost', r.segments_lost,
          'acknowledged', (r.segment_acknowledged_at IS NOT NULL)::text, 'raisedBy', 'system'));
    INSERT INTO agent_run_pending_cancel AS q (run_id, tenant_id, thread_id)
      VALUES (r.id, r.tenant_id, r.thread_id)
      ON CONFLICT ON CONSTRAINT agent_run_pending_cancel_pkey DO UPDATE SET kind = 'cancel', segment_no = NULL, attempts = 1,
        created_at = now(), next_attempt_at = now() + interval '2 minutes',
        generation = gen_random_uuid()
      RETURNING q.generation INTO v_gen;
    run_id := r.id;
    thread_id := r.thread_id;
    kind := 'cancel';
    segment_no := NULL;
    generation := v_gen;
    RETURN NEXT;
  END LOOP;
END $$;

-- Fails lost runs nobody resumed within 7 days, or whose assessment version has closed (they can
-- no longer be resumed). Runs locked first; the queue row is upgraded to a cancel or inserted.
CREATE FUNCTION end_lost_agent_runs(p_batch integer)
RETURNS TABLE (run_id uuid, thread_id uuid, kind text, segment_no integer, generation uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_gen uuid;
BEGIN
  FOR r IN
    SELECT a.id, a.tenant_id, a.thread_id, a.segments_lost,
      (a.interrupted_at < now() - interval '7 days') AS aged
    FROM agent_run a
    WHERE a.status = 'interrupted' AND a.end_reason = 'segment_lost'
      AND (a.interrupted_at < now() - interval '7 days'
        OR EXISTS (SELECT 1 FROM assessment_version v WHERE v.tenant_id = a.tenant_id
          AND v.id = a.version_id AND v.immutable_at IS NOT NULL))
    ORDER BY a.interrupted_at
    LIMIT least(greatest(p_batch, 1), 1000)
    FOR UPDATE OF a SKIP LOCKED
  LOOP
    UPDATE agent_run a SET status = 'failed', ended_at = now(), row_version = a.row_version + 1
      WHERE a.id = r.id AND a.tenant_id = r.tenant_id AND a.status = 'interrupted'
        AND a.end_reason = 'segment_lost';
    IF NOT FOUND THEN
      CONTINUE;
    END IF;
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'agentRunLostExpired', 'success', 'agent_run', r.id::text,
        jsonb_build_object('reason', CASE WHEN r.aged THEN 'lost_not_resumed' ELSE 'version_closed' END,
          'threadId', r.thread_id::text, 'segmentsLost', r.segments_lost,
          'runFailed', 'true', 'raisedBy', 'system'));
    UPDATE agent_run_pending_cancel p SET kind = 'cancel', segment_no = NULL, attempts = 1,
        created_at = now(), next_attempt_at = now() + interval '2 minutes',
        generation = gen_random_uuid()
      WHERE p.run_id = r.id AND p.tenant_id = r.tenant_id
      RETURNING p.generation INTO v_gen;
    IF NOT FOUND THEN
      INSERT INTO agent_run_pending_cancel (run_id, tenant_id, thread_id)
        VALUES (r.id, r.tenant_id, r.thread_id)
        RETURNING agent_run_pending_cancel.generation INTO v_gen;
    END IF;
    run_id := r.id;
    thread_id := r.thread_id;
    kind := 'cancel';
    segment_no := NULL;
    generation := v_gen;
    RETURN NEXT;
  END LOOP;
END $$;

DROP FUNCTION claim_agent_run_cancels(integer);
CREATE FUNCTION claim_agent_run_cancels(p_batch integer)
RETURNS TABLE (run_id uuid, thread_id uuid, claim integer, kind text, segment_no integer,
  generation uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_status text;
BEGIN
  -- Give up on rows the AI service never confirmed: after 8 counted attempts (a STOPPING answer is
  -- not counted, see settle) or 6 hours, once the last lease has run out. Not locked here: the run
  -- is locked before the queue row (lock order), both with SKIP LOCKED.
  FOR r IN
    SELECT p.run_id, p.tenant_id, p.thread_id, p.attempts, p.created_at, p.kind, p.generation
    FROM agent_run_pending_cancel p
    WHERE p.next_attempt_at <= now()
      AND (p.attempts >= 8 OR p.created_at < now() - interval '6 hours')
    ORDER BY p.next_attempt_at
    LIMIT least(greatest(p_batch, 1), 1000)
  LOOP
    v_status := NULL;
    IF r.kind = 'stop' THEN
      -- Visible to the owner only while it is a lost run (or running): lock it first.
      SELECT a.status INTO v_status FROM agent_run a
        WHERE a.id = r.run_id AND a.tenant_id = r.tenant_id;
      IF FOUND THEN
        PERFORM 1 FROM agent_run a WHERE a.id = r.run_id AND a.tenant_id = r.tenant_id
          FOR UPDATE SKIP LOCKED;
        IF NOT FOUND THEN
          CONTINUE; -- a customer request holds the run: next pass
        END IF;
      END IF;
    END IF;
    -- Re-checked under the lock: a settle may have changed the row since it was read (review R1 L2).
    PERFORM 1 FROM agent_run_pending_cancel p
      WHERE p.run_id = r.run_id AND p.generation = r.generation AND p.next_attempt_at <= now()
        AND (p.attempts >= 8 OR p.created_at < now() - interval '6 hours')
      FOR UPDATE SKIP LOCKED;
    IF NOT FOUND THEN
      CONTINUE;
    END IF;
    IF r.kind = 'stop' AND v_status = 'interrupted' THEN
      -- The old worker never confirmed its stop: the run cannot be resumed safely; fail it and owe
      -- the thread a cancel (round 2 M2).
      UPDATE agent_run a SET status = 'failed', ended_at = now(), row_version = a.row_version + 1
        WHERE a.id = r.run_id AND a.tenant_id = r.tenant_id AND a.status = 'interrupted'
          AND a.end_reason = 'segment_lost';
      UPDATE agent_run_pending_cancel p SET kind = 'cancel', segment_no = NULL, attempts = 0,
          created_at = now(), next_attempt_at = now(), generation = gen_random_uuid()
        WHERE p.run_id = r.run_id AND p.generation = r.generation;
      INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
        VALUES (r.tenant_id, NULL, 'agentRunStopAbandoned', 'failure', 'agent_run', r.run_id::text,
          jsonb_build_object('reason', 'stop_unconfirmed', 'threadId', r.thread_id::text,
            'claims', r.attempts, 'runFailed', 'true',
            'pendingSince', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
            'raisedBy', 'system'));
      CONTINUE;
    END IF;
    DELETE FROM agent_run_pending_cancel p WHERE p.run_id = r.run_id AND p.generation = r.generation;
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL,
        CASE WHEN r.kind = 'stop' THEN 'agentRunStopSuperseded' ELSE 'agentRunCancelAbandoned' END,
        'failure', 'agent_run', r.run_id::text,
        jsonb_build_object('reason', CASE WHEN r.kind = 'stop' THEN 'stop_stale' ELSE 'cancel_unconfirmed' END,
          'threadId', r.thread_id::text, 'claims', r.attempts,
          'pendingSince', to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'raisedBy', 'system'));
  END LOOP;

  -- Claim due rows, oldest first; the backoff is also the lease (2 minutes for a stop).
  RETURN QUERY
    WITH due AS (
      SELECT p.run_id FROM agent_run_pending_cancel p
      WHERE p.next_attempt_at <= now() AND p.attempts < 8
        AND p.created_at >= now() - interval '6 hours'
      ORDER BY p.next_attempt_at
      LIMIT least(greatest(p_batch, 1), 1000)
      FOR UPDATE SKIP LOCKED),
    claimed AS (
      UPDATE agent_run_pending_cancel p SET attempts = p.attempts + 1,
        next_attempt_at = now() + CASE WHEN p.kind = 'stop' THEN interval '2 minutes'
          ELSE interval '1 minute' * power(2, least(p.attempts + 1, 4)) END
      FROM due WHERE p.run_id = due.run_id
      RETURNING p.run_id, p.thread_id, p.attempts, p.created_at, p.kind, p.segment_no, p.generation)
    SELECT c.run_id, c.thread_id, c.attempts, c.kind, c.segment_no, c.generation
    FROM claimed c ORDER BY c.created_at;
END $$;

-- Each row is given as (run, claim, generation): a row re-claimed or upgraded since is left alone.
-- confirmed: deleted. unsent: due again, the attempt not counted. stopping (a stop answered 409
-- STOPPING: the old worker is still running): not counted, due again in 2 minutes.
DROP FUNCTION settle_agent_run_cancels(uuid[], integer[], uuid[], integer[]);
CREATE FUNCTION settle_agent_run_cancels(
  p_confirmed uuid[], p_confirmed_claims integer[], p_confirmed_generations uuid[],
  p_unsent uuid[], p_unsent_claims integer[], p_unsent_generations uuid[],
  p_stopping uuid[], p_stopping_claims integer[], p_stopping_generations uuid[])
RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF coalesce(cardinality(p_confirmed), 0) > 2000 OR coalesce(cardinality(p_unsent), 0) > 2000
     OR coalesce(cardinality(p_stopping), 0) > 2000
     OR coalesce(cardinality(p_confirmed), 0) <> coalesce(cardinality(p_confirmed_claims), 0)
     OR coalesce(cardinality(p_confirmed), 0) <> coalesce(cardinality(p_confirmed_generations), 0)
     OR coalesce(cardinality(p_unsent), 0) <> coalesce(cardinality(p_unsent_claims), 0)
     OR coalesce(cardinality(p_unsent), 0) <> coalesce(cardinality(p_unsent_generations), 0)
     OR coalesce(cardinality(p_stopping), 0) <> coalesce(cardinality(p_stopping_claims), 0)
     OR coalesce(cardinality(p_stopping), 0) <> coalesce(cardinality(p_stopping_generations), 0) THEN
    RAISE EXCEPTION 'psc:agent_run_cancel_batch';
  END IF;
  DELETE FROM agent_run_pending_cancel p
    USING unnest(coalesce(p_confirmed, '{}'), coalesce(p_confirmed_claims, '{}'),
      coalesce(p_confirmed_generations, '{}')) AS s(id, claim, gen)
    WHERE p.run_id = s.id AND p.attempts = s.claim AND p.generation = s.gen;
  UPDATE agent_run_pending_cancel p SET attempts = greatest(p.attempts - 1, 0), next_attempt_at = now()
    FROM unnest(coalesce(p_unsent, '{}'), coalesce(p_unsent_claims, '{}'),
      coalesce(p_unsent_generations, '{}')) AS s(id, claim, gen)
    WHERE p.run_id = s.id AND p.attempts = s.claim AND p.generation = s.gen
      AND p.next_attempt_at > now();
  UPDATE agent_run_pending_cancel p SET attempts = greatest(p.attempts - 1, 0),
      next_attempt_at = now() + interval '2 minutes'
    FROM unnest(coalesce(p_stopping, '{}'), coalesce(p_stopping_claims, '{}'),
      coalesce(p_stopping_generations, '{}')) AS s(id, claim, gen)
    WHERE p.run_id = s.id AND p.attempts = s.claim AND p.generation = s.gen AND p.kind = 'stop';
END $$;

-- ---------- Tenant-bound definers (customer requests) ----------

-- Queues the cancel owed for a run that ended failed or cancelled in this transaction: upgrades a
-- pending stop (fresh generation, so the settle of a stop still in flight cannot delete it),
-- returns an existing cancel, or inserts one. Returns the (claim, generation) the dispatch settles.
CREATE FUNCTION queue_agent_run_cancel(p_run uuid, p_thread uuid)
RETURNS TABLE (claim integer, generation uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_claim integer;
  v_gen uuid;
BEGIN
  IF v_tenant IS NULL THEN
    RAISE EXCEPTION 'psc:tenant_context_missing';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM agent_run a WHERE a.tenant_id = v_tenant AND a.id = p_run
      AND a.thread_id = p_thread AND a.status IN ('failed', 'cancelled') AND a.ended_at = now()) THEN
    RAISE EXCEPTION 'psc:agent_run_cancel_not_ended';
  END IF;
  UPDATE agent_run_pending_cancel p SET kind = 'cancel', segment_no = NULL, attempts = 1,
      created_at = now(), next_attempt_at = now() + interval '2 minutes',
      generation = gen_random_uuid()
    WHERE p.run_id = p_run AND p.tenant_id = v_tenant AND p.kind = 'stop'
    RETURNING p.attempts, p.generation INTO v_claim, v_gen;
  IF NOT FOUND THEN
    SELECT p.attempts, p.generation INTO v_claim, v_gen FROM agent_run_pending_cancel p
      WHERE p.run_id = p_run AND p.tenant_id = v_tenant;
    IF NOT FOUND THEN
      INSERT INTO agent_run_pending_cancel (run_id, tenant_id, thread_id)
        VALUES (p_run, v_tenant, p_thread)
        RETURNING agent_run_pending_cancel.attempts, agent_run_pending_cancel.generation
        INTO v_claim, v_gen;
    END IF;
  END IF;
  claim := v_claim;
  generation := v_gen;
  RETURN NEXT;
END $$;

-- Read-only: whether a stop (or any owed row) is still pending for the run (STOP_PENDING).
CREATE FUNCTION check_agent_run_stop(p_run uuid)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
BEGIN
  IF v_tenant IS NULL THEN
    RAISE EXCEPTION 'psc:tenant_context_missing';
  END IF;
  RETURN EXISTS (SELECT 1 FROM agent_run_pending_cancel p
    WHERE p.run_id = p_run AND p.tenant_id = v_tenant);
END $$;

-- A resume met a process still running an earlier segment (409 PREVIOUS_SEGMENT_ACTIVE): the run
-- goes back to interrupted 'segment_lost' without counting a loss, so the initiator can try again.
CREATE FUNCTION return_agent_run_to_lost(p_run uuid, p_segment integer)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
BEGIN
  IF v_tenant IS NULL THEN
    RAISE EXCEPTION 'psc:tenant_context_missing';
  END IF;
  -- Only a resume (segment 2 or later) of a lost segment, not yet acknowledged (review R1 M1); the
  -- trigger keeps the original loss time and counts no loss.
  UPDATE agent_run a SET status = 'interrupted', end_reason = 'segment_lost',
      row_version = a.row_version + 1
    WHERE a.id = p_run AND a.tenant_id = v_tenant AND a.status = 'running'
      AND a.segment_no = p_segment AND p_segment >= 2 AND a.resumed_from = 'segment_lost'
      AND a.segment_acknowledged_at IS NULL;
  RETURN FOUND;
END $$;

-- ---------- Grants ----------
REVOKE ALL ON FUNCTION expire_agent_runs(integer, boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION end_lost_agent_runs(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION claim_agent_run_cancels(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION settle_agent_run_cancels(uuid[], integer[], uuid[], uuid[], integer[], uuid[],
  uuid[], integer[], uuid[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION queue_agent_run_cancel(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION check_agent_run_stop(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION return_agent_run_to_lost(uuid, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION expire_agent_runs(integer, boolean) TO psc_app;
GRANT EXECUTE ON FUNCTION end_lost_agent_runs(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION claim_agent_run_cancels(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION settle_agent_run_cancels(uuid[], integer[], uuid[], uuid[], integer[],
  uuid[], uuid[], integer[], uuid[]) TO psc_app;
GRANT EXECUTE ON FUNCTION queue_agent_run_cancel(uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION check_agent_run_stop(uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION return_agent_run_to_lost(uuid, integer) TO psc_app;
