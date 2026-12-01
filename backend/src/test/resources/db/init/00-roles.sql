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
