"""The end-to-end test helpers for PostgreSQL checkpoints (ADR-0003 amendment 2, R3): the test-profile
config section, the idempotent database set-up and the KEK file that survives a restart."""

from __future__ import annotations

import stat
import tomllib
from pathlib import Path

import pytest
from support.postgres import Postgres

from psc_ai_orchestrator import testing
from psc_ai_orchestrator.checkpoint.crypto import LocalKek


def test_write_config_selects_postgres_checkpoints_only_when_asked(tmp_path: Path) -> None:
    base = {
        "ca": tmp_path / "ca.pem",
        "server_cert": tmp_path / "s.pem",
        "server_key": tmp_path / "s.key",
        "client_cert": tmp_path / "c.pem",
        "client_key": tmp_path / "c.key",
        "core_subject": "CN=psc-core,O=PSC Test",
        "core_host": "localhost",
        "core_port": 9,
    }
    memory = tomllib.loads(testing.config_text(**base))  # type: ignore[arg-type]
    assert memory["checkpoints"] == {"mode": "memory"}
    cp = {"host": "127.0.0.1", "port": 5432, "password_file": tmp_path / "pw", "kek_file": tmp_path / "kek"}
    postgres = tomllib.loads(testing.config_text(**base, checkpoints=cp))  # type: ignore[arg-type]
    assert postgres["profile"] == "test"
    assert postgres["checkpoints"] == {
        "mode": "postgres",
        "host": "127.0.0.1",
        "port": 5432,
        "database": "psc_checkpoints",
        "user": "psc_checkpoints",
        "password_file": str(tmp_path / "pw"),
        "kek_file": str(tmp_path / "kek"),
        "ssl": False,
    }


def test_the_kek_file_is_private_and_loads(tmp_path: Path) -> None:
    out = tmp_path / "kek"
    testing.write_kek(out)
    assert stat.S_IMODE(out.stat().st_mode) == 0o600
    LocalKek.from_file(out)  # a valid 256-bit key


def test_init_checkpoints_is_idempotent_and_keeps_the_role_dml_only(postgres: Postgres) -> None:
    # The fixture created the role and database already; a leftover privilege is removed again.
    admin = postgres.admin("postgres")
    try:
        admin.run("ALTER ROLE psc_checkpoints CREATEDB")
    finally:
        admin.close()
    testing.init_checkpoints(
        "127.0.0.1", postgres.port, "postgres", postgres.admin_password, "postgres", postgres.role_password
    )
    conn = postgres.service()  # the password still works
    try:
        columns = {
            r[0]
            for r in conn.run(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'ckpt_thread'"
            )
        }
        assert {"segment", "stopped"} <= columns
        [[role]] = conn.run(
            "SELECT rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls"
            " FROM pg_roles WHERE rolname = 'psc_checkpoints'"
        )
        assert role is False
        [[db_create, schema_create]] = conn.run(
            "SELECT has_database_privilege('psc_checkpoints', 'CREATE'),"
            " has_schema_privilege('public', 'CREATE')"
        )
        assert (db_create, schema_create) == (False, False)
        [[owns]] = conn.run("SELECT count(*) FROM pg_tables WHERE tableowner = 'psc_checkpoints'")
        assert owns == 0
    finally:
        conn.close()


def test_init_checkpoints_refuses_a_non_loopback_host() -> None:
    with pytest.raises(SystemExit, match="loopback"):
        testing.init_checkpoints("db.example.com", 5432, "postgres", "x", "postgres", "a" * 16)


def test_the_kek_file_mode_is_reset_on_an_existing_file(tmp_path: Path) -> None:
    out = tmp_path / "kek"
    out.write_text("old")
    out.chmod(0o644)
    testing.write_kek(out)
    assert stat.S_IMODE(out.stat().st_mode) == 0o600
