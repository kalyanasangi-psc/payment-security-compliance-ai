-- LOCAL DEVELOPMENT AND TESTS ONLY. Production roles are created by infrastructure as code.
-- Synthetic credentials; never reused anywhere else.
CREATE ROLE psc_owner LOGIN PASSWORD 'psc_owner_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
CREATE ROLE psc_app   LOGIN PASSWORD 'psc_app_local_only'   NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
-- Pack operator role (ADR-0033 §5): writes platform pack tables through the operator command only.
CREATE ROLE psc_pack_admin LOGIN PASSWORD 'psc_pack_admin_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
CREATE DATABASE psc OWNER psc_owner;
\connect psc
REVOKE ALL ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA psc AUTHORIZATION psc_owner;
GRANT USAGE ON SCHEMA psc TO psc_app;
ALTER ROLE psc_app SET search_path = psc;
ALTER ROLE psc_owner SET search_path = psc;
GRANT USAGE ON SCHEMA psc TO psc_pack_admin;
ALTER ROLE psc_pack_admin SET search_path = psc;
-- Audit Merkle batcher and verifier (ADR-0017 amendment 1): read-only on audited tables.
CREATE ROLE psc_audit LOGIN PASSWORD 'psc_audit_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
CREATE ROLE psc_audit_verifier LOGIN PASSWORD 'psc_audit_verifier_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA psc TO psc_audit, psc_audit_verifier;
ALTER ROLE psc_audit SET search_path = psc;
ALTER ROLE psc_audit_verifier SET search_path = psc;
ALTER ROLE psc_audit SET timezone = 'UTC';
ALTER ROLE psc_audit_verifier SET timezone = 'UTC';
-- Audit restore procedure (ADR-0017 amendment 2, A2): declares epochs and recovers batches only.
CREATE ROLE psc_audit_restore LOGIN PASSWORD 'psc_audit_restore_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA psc TO psc_audit_restore;
ALTER ROLE psc_audit_restore SET search_path = psc;
ALTER ROLE psc_audit_restore SET timezone = 'UTC';
-- Admin listener (ADR-0034): the only role with access to operator and admin tables.
CREATE ROLE psc_admin LOGIN PASSWORD 'psc_admin_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA psc TO psc_admin;
ALTER ROLE psc_admin SET search_path = psc;

-- Outbox relay and local event queue (ADR-0002 local implementation, V22): executes the relay and
-- queue definers only; no table privileges. psc_app keeps only the consumers' ledger definer.
CREATE ROLE psc_events LOGIN PASSWORD 'psc_events_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA psc TO psc_events;
ALTER ROLE psc_events SET search_path = psc;
ALTER ROLE psc_events SET timezone = 'UTC';

-- Evidence provenance check (release gate 7, V24). psc_provenance_reader (NOLOGIN) owns the facts
-- definer and holds column-level SELECT on the evidence metadata it reads, under its own RLS
-- policies; psc_owner is a member only so that the migration can hand the function over, without
-- inheriting (so the reader's policies and column grants never reach psc_owner's own definers).
-- psc_provenance_verifier (LOGIN, the verifier command) may only execute that function.
CREATE ROLE psc_provenance_reader NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA psc TO psc_provenance_reader;
GRANT psc_provenance_reader TO psc_owner WITH INHERIT FALSE, SET TRUE;
CREATE ROLE psc_provenance_verifier LOGIN PASSWORD 'psc_provenance_verifier_local_only' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA psc TO psc_provenance_verifier;
ALTER ROLE psc_provenance_verifier SET search_path = psc;
ALTER ROLE psc_provenance_verifier SET timezone = 'UTC';

-- Limits (ADR-0024 rev 6), as DatabaseRoles gives them on AWS; DatabaseSetupTest compares the two.
-- An idle or long transaction would hold back the audit batches (review 1.3b H1). The migration tool
-- holds its lock in a transaction that waits for all migrations, so psc_owner gets an hour.
ALTER ROLE psc_owner SET lock_timeout = '10s';
ALTER ROLE psc_owner SET idle_in_transaction_session_timeout = '1h';
ALTER ROLE psc_owner SET transaction_timeout = '1h';
ALTER ROLE psc_app SET statement_timeout = '30s';
ALTER ROLE psc_app SET lock_timeout = '5s';
ALTER ROLE psc_app SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_app SET transaction_timeout = '5min';
ALTER ROLE psc_admin SET statement_timeout = '60s';
ALTER ROLE psc_admin SET lock_timeout = '10s';
ALTER ROLE psc_admin SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_admin SET transaction_timeout = '5min';
ALTER ROLE psc_events SET statement_timeout = '30s';
ALTER ROLE psc_events SET lock_timeout = '5s';
ALTER ROLE psc_events SET idle_in_transaction_session_timeout = '30s';
ALTER ROLE psc_events SET transaction_timeout = '5min';
ALTER ROLE psc_audit SET statement_timeout = '4min';
ALTER ROLE psc_audit SET lock_timeout = '10s';
ALTER ROLE psc_audit SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_audit SET transaction_timeout = '10min';
ALTER ROLE psc_audit_verifier SET statement_timeout = '4min';
ALTER ROLE psc_audit_verifier SET lock_timeout = '10s';
ALTER ROLE psc_audit_verifier SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_audit_verifier SET transaction_timeout = '10min';
ALTER ROLE psc_audit_restore SET statement_timeout = '4min';
ALTER ROLE psc_audit_restore SET lock_timeout = '10s';
ALTER ROLE psc_audit_restore SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_audit_restore SET transaction_timeout = '1h';
ALTER ROLE psc_provenance_verifier SET statement_timeout = '60s';
ALTER ROLE psc_provenance_verifier SET lock_timeout = '5s';
ALTER ROLE psc_provenance_verifier SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_provenance_verifier SET transaction_timeout = '10min';
ALTER ROLE psc_pack_admin SET statement_timeout = '60s';
ALTER ROLE psc_pack_admin SET lock_timeout = '10s';
ALTER ROLE psc_pack_admin SET idle_in_transaction_session_timeout = '60s';
ALTER ROLE psc_pack_admin SET transaction_timeout = '5min';
