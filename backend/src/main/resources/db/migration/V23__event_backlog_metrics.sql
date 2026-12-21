-- Event backlog metrics (ADR-0002 local implementation; review of V22: no signal for a stalled
-- relay or consumer; operations/ALARMS.md D-08, D-11, D-12).
--
-- event_backlog() returns aggregates only (no event, message or tenant identifiers, no event
-- types): the unrelayed outbox, and per queue the messages ready for delivery and the dead ones,
-- each as a count and the age in seconds of the oldest. Core reads it on the event scheduler and
-- publishes gauges (EventBacklogMetrics).
--   * outbox: every unrelayed event, aged from created_at (a stalled relay).
--   * ready: messages not dead whose visible_at has passed, of active tenants only, aged from
--     visible_at (a stalled consumer). A message under a lease or in backoff is not ready; an
--     inactive tenant's messages wait on purpose (receive_event_messages skips them) and are not
--     counted, so a suspended tenant cannot hold the alarm on.
--   * dead: dead-lettered messages, aged from dead_at (the local stand-in for a DLQ, D-08).
-- A queue with no ready or dead message returns no row of that kind; the caller reads that as 0.
--
-- Cross-tenant and read-only, executable by psc_events only (as the relay and queue definers, V22).
-- The counts are bounded by the partial indexes on unrelayed, not-dead and dead rows.
--
-- Rollback (forward-only; a later migration would): DROP FUNCTION event_backlog(). No data changes.

CREATE FUNCTION event_backlog()
RETURNS TABLE (kind text, queue text, items bigint, oldest_age_seconds double precision)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT 'outbox'::text, NULL::text, count(*),
    extract(epoch FROM now() - min(o.created_at))::double precision
  FROM outbox_event o WHERE o.relayed_at IS NULL
  UNION ALL
  SELECT 'ready'::text, m.queue, count(*),
    extract(epoch FROM now() - min(m.visible_at))::double precision
  FROM event_message m JOIN tenant t ON t.id = m.tenant_id AND t.status = 'active'
  WHERE m.dead_at IS NULL AND m.visible_at <= now()
  GROUP BY m.queue
  UNION ALL
  SELECT 'dead'::text, m.queue, count(*),
    extract(epoch FROM now() - min(m.dead_at))::double precision
  FROM event_message m WHERE m.dead_at IS NOT NULL
  GROUP BY m.queue
$$;

REVOKE ALL ON FUNCTION event_backlog() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION event_backlog() TO psc_events;
