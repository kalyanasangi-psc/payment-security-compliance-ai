-- Relay role split (ADR-0002 local implementation; security review of V21, M2; THREAT_MODEL TM-63).
-- The relay and queue definers move from psc_app, the customer-facing runtime role, to psc_events,
-- which Core reaches only through its own small pool (EventsDatabase). Code running as psc_app can
-- then no longer mark a claimed event relayed without enqueuing it, receive or count other
-- tenants' messages, or purge. psc_app keeps record_consumed_event: the consumers' ledger entry is
-- written in the tenant transaction of the consumer's effect, under RLS, for a held message of the
-- bound tenant only.
--
-- psc_events is created by IaC (locally by db/init/00-roles.sql) before this migration runs: LOGIN,
-- NOSUPERUSER, NOCREATEDB, NOCREATEROLE, NOBYPASSRLS, USAGE on schema psc, no table privileges. A
-- local database created before V22 needs the role added (or its volume recreated).
--
-- Rollback (forward-only; a later migration would): grant the functions back to psc_app and revoke
-- them from psc_events. No data changes.

REVOKE EXECUTE ON FUNCTION relay_outbox_claim(integer, integer) FROM psc_app;
GRANT EXECUTE ON FUNCTION relay_outbox_claim(integer, integer) TO psc_events;
REVOKE EXECUTE ON FUNCTION relay_outbox_mark(uuid[]) FROM psc_app;
GRANT EXECUTE ON FUNCTION relay_outbox_mark(uuid[]) TO psc_events;
REVOKE EXECUTE ON FUNCTION enqueue_event_messages(text, uuid[]) FROM psc_app;
GRANT EXECUTE ON FUNCTION enqueue_event_messages(text, uuid[]) TO psc_events;
REVOKE EXECUTE ON FUNCTION receive_event_messages(text, integer, integer) FROM psc_app;
GRANT EXECUTE ON FUNCTION receive_event_messages(text, integer, integer) TO psc_events;
REVOKE EXECUTE ON FUNCTION event_message_tenant(text, uuid, uuid) FROM psc_app;
GRANT EXECUTE ON FUNCTION event_message_tenant(text, uuid, uuid) TO psc_events;
REVOKE EXECUTE ON FUNCTION delete_event_message(text, uuid, uuid) FROM psc_app;
GRANT EXECUTE ON FUNCTION delete_event_message(text, uuid, uuid) TO psc_events;
REVOKE EXECUTE ON FUNCTION release_event_message(text, uuid, uuid, integer) FROM psc_app;
GRANT EXECUTE ON FUNCTION release_event_message(text, uuid, uuid, integer) TO psc_events;
REVOKE EXECUTE ON FUNCTION return_event_messages(text, uuid[], uuid[]) FROM psc_app;
GRANT EXECUTE ON FUNCTION return_event_messages(text, uuid[], uuid[]) TO psc_events;
REVOKE EXECUTE ON FUNCTION dead_letter_event_message(text, uuid, uuid, text) FROM psc_app;
GRANT EXECUTE ON FUNCTION dead_letter_event_message(text, uuid, uuid, text) TO psc_events;
REVOKE EXECUTE ON FUNCTION purge_event_tables(integer) FROM psc_app;
GRANT EXECUTE ON FUNCTION purge_event_tables(integer) TO psc_events;
