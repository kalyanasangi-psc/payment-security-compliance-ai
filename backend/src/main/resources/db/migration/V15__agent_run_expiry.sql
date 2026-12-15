-- Increment 1.5d (V15): runs still 'running' after their segment deadline are ended (security review
-- 1.5c-2 I1: an ambiguous commit, a lost runtime answer or an undispatched start could leave a run
-- running for ever). Additive only: no existing row changes meaning.
--
-- Write path enforced here, independently of the Java code:
--   * expire_agent_runs is the only cross-tenant writer of agent_run. It moves a run from 'running'
--     to 'failed' (with ended_at) only once its segment deadline has passed, writes one audit row per
--     run in the run's own tenant, and returns identifiers only (run id, thread id). It never touches
--     interrupted, ended or not-yet-due runs, and leaves unreviewed_requirements NULL ("the segment
--     did not report": every requirement of the run is treated as unreviewed, V14).
--   * The owner policies below are as narrow as the function: the owner reads running runs and may
--     only turn a running run into a failed one. The V13 triggers (identity, transitions, ended runs
--     immutable) and the V14 trigger still apply to the owner.
--   * psc_app may only call the function (like requeue_expired_review_tasks, V5); its own writes stay
--     under the tenant policy.

-- Finds due runs without scanning ended ones.
CREATE INDEX agent_run_running_deadline ON agent_run (segment_ends_at) WHERE status = 'running';

-- FORCE RLS binds the definer (owner) too: the narrowest policies that let it do this one thing. An
-- UPDATE whose WHERE reads the table checks the new row against the SELECT policy as well, so the
-- read policy also admits a failed row, but only one failed in the current transaction (ended_at =
-- now(), the transaction timestamp the function writes): historical runs stay invisible to every
-- owner definer (security review 1.5d L1).
CREATE POLICY owner_read_running_runs ON agent_run FOR SELECT TO psc_owner
  USING (status = 'running' OR (status = 'failed' AND ended_at = now()));
CREATE POLICY owner_fail_running_runs ON agent_run FOR UPDATE TO psc_owner
  USING (status = 'running') WITH CHECK (status = 'failed' AND ended_at IS NOT NULL);

CREATE FUNCTION expire_agent_runs(p_batch integer)
RETURNS TABLE (run_id uuid, thread_id uuid)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
BEGIN
  FOR r IN
    -- SKIP LOCKED: concurrent sweeps (several Core replicas) and in-flight customer requests that
    -- hold the row never block each other, and each run is failed by exactly one transaction.
    SELECT a.id, a.tenant_id, a.thread_id, a.segment_no, a.segment_ends_at
    FROM agent_run a
    WHERE a.status = 'running' AND a.segment_ends_at < now()
    ORDER BY a.segment_ends_at
    LIMIT least(greatest(p_batch, 1), 1000)
    FOR UPDATE SKIP LOCKED
  LOOP
    UPDATE agent_run a SET status = 'failed', ended_at = now(), row_version = a.row_version + 1
      WHERE a.id = r.id AND a.tenant_id = r.tenant_id AND a.status = 'running';
    IF NOT FOUND THEN
      CONTINUE;
    END IF;
    -- Audited in the run's tenant; salt, txid and occurred_at are stamped by the V6 trigger.
    INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
      VALUES (r.tenant_id, NULL, 'agentRunExpired', 'success', 'agent_run', r.id::text,
        jsonb_build_object('reason', 'segment_deadline', 'threadId', r.thread_id::text,
          'segmentNo', r.segment_no,
          'segmentEndsAt', to_char(r.segment_ends_at AT TIME ZONE 'UTC',
            'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'runFailed', 'true', 'raisedBy', 'system'));
    run_id := r.id;
    thread_id := r.thread_id;
    RETURN NEXT;
  END LOOP;
END $$;

REVOKE ALL ON FUNCTION expire_agent_runs(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION expire_agent_runs(integer) TO psc_app;
