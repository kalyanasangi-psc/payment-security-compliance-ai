-- Follow-up to V16 (V17): the compensating cancel after a failed start or resume, and a customer's
-- cancel the AI service did not confirm, go through the same durable queue as the expiry's cancels
-- (agent_run_pending_cancel), so they are retried by the expiry sweep instead of being lost.
-- Additive only: no existing row changes meaning.
--
-- Write path enforced here, independently of the Java code:
--   * psc_app may insert a pending cancel, in the bound tenant only (tenant_isolation policy, V16),
--     naming only the run, its tenant and its thread (column grant). It still cannot read, change or
--     delete queue rows: retries and clearing stay with the V16 definer functions.
--   * The trigger below fixes the rest of every new row, whoever inserts it: the row is born claimed
--     once (attempts = 1, leased 2 minutes, created now), and only for a run that ended cancelled or
--     failed in the last 10 minutes, whose thread it names. The window bounds what a faulty caller
--     can queue (no historical runs, no re-queueing after a give-up; security review V17 L1); both
--     real callers queue within seconds of the end. So a queued cancel can never stop a running or
--     interrupted (resumable) run. It runs as the inserting role, so psc_app sees the run only
--     under the tenant policy, and the expiry definer only a run it failed in the same transaction
--     (V15 owner read policy). expire_agent_runs therefore depends on that policy showing a run
--     failed with ended_at = now() (the transaction timestamp): changing either breaks every expiry
--     batch, which AgentRunExpiryTest would show (security review V17 I4).
--   * The trigger runs before the RLS check and the foreign key, so a run of another tenant always
--     fails with the same psc:agent_run_cancel_not_ended, whether it exists or not: no existence
--     oracle. Insert-only, but ON CONFLICT DO NOTHING tells psc_app whether a cancel is already
--     queued for an ended run of its own tenant (one bit, same tenant; accepted, review V17 I1).
--   * Since V17 the V16 statement "psc_app has no privilege on the table" no longer holds: it has
--     this column-limited INSERT, checked by the trigger (SchemaGuardTest pins it).
--
-- Rollback (forward-only; a later migration would, in this order, since the trigger is what keeps
-- the grant inside the tenant and to ended runs): REVOKE INSERT ON agent_run_pending_cancel FROM
-- psc_app; DROP TRIGGER agent_run_pending_cancel_insert ON agent_run_pending_cancel; DROP FUNCTION
-- check_agent_run_pending_cancel_insert(). Rows already queued are then retried as V16 rows.

CREATE FUNCTION check_agent_run_pending_cancel_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM agent_run a WHERE a.tenant_id = NEW.tenant_id AND a.id = NEW.run_id
      AND a.thread_id = NEW.thread_id AND a.status IN ('failed', 'cancelled')
      AND a.ended_at > now() - interval '10 minutes') THEN
    RAISE EXCEPTION 'psc:agent_run_cancel_not_ended';
  END IF;
  NEW.attempts := 1;
  NEW.next_attempt_at := now() + interval '2 minutes';
  NEW.created_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER agent_run_pending_cancel_insert BEFORE INSERT ON agent_run_pending_cancel
  FOR EACH ROW EXECUTE FUNCTION check_agent_run_pending_cancel_insert();

GRANT INSERT (run_id, tenant_id, thread_id) ON agent_run_pending_cancel TO psc_app;
