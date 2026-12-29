"""Configuration of the AI service for end-to-end tests and for ``make local``.

Writes a TOML with ``profile = "test"`` (or ``--profile local``), in-memory (or, with
``--checkpoint-*``, PostgreSQL) checkpoints and the fake model (or, with ``--model-key-file``, Claude
through Anthropic's API). The service refuses all of these outside the local and test profiles, so
this file cannot configure a production service::

    python -I -m psc_ai_orchestrator.testing write-config --out <dir>/ai.toml \\
        --ca <ca.pem> --server-cert <server.crt.pem> --server-key <server.key.pem> \\
        --client-cert <ai.crt.pem> --client-key <ai.key.pem> \\
        --core-subject "CN=psc-core,O=PSC Test" --core-host localhost --core-port <tool listener port> \\
        [--port 0] [--ready-file <dir>/ai.ready.json]
        [--fake-mode scripted|adversarial] [--fake-script <json>]
        [--profile test|local] [--model-key-file <f> --spend-file <f>]

    python -I -m psc_ai_orchestrator.server --config <dir>/ai.toml

PostgreSQL checkpoints that survive a restart (ADR-0003 amendment 2, gate 21's worker kill); for a
local test container only (loopback host, no TLS), never a shared or production database::

    python -I -m psc_ai_orchestrator.testing init-checkpoints --host <h> --port <p> \
        --admin-user <u> --admin-password-file <f> --admin-database <db> --role-password-file <f>
    python -I -m psc_ai_orchestrator.testing write-kek --out <dir>/kek
    ... write-config ... --checkpoint-host <h> --checkpoint-port <p> \
        --checkpoint-password-file <f> --checkpoint-kek-file <dir>/kek

The server prints ``PSC_AI_READY {"port": ..., "clientCertificateThumbprint": ...}`` (and writes the
JSON to the ready file) once it listens.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import sys
from pathlib import Path
from typing import Any

from psc_ai_orchestrator.telemetry import disable_tracing


def _quote(value: str) -> str:
    return json.dumps(value)  # a TOML basic string is a JSON string for these values


def config_text(
    *,
    ca: Path,
    server_cert: Path,
    server_key: Path,
    client_cert: Path,
    client_key: Path,
    core_subject: str,
    core_host: str,
    core_port: int,
    port: int = 0,
    ready_file: Path | None = None,
    fake_mode: str = "scripted",
    fake_script: Path | None = None,
    checkpoints: dict[str, Any] | None = None,
    obo_public_key: Path | None = None,
    profile: str = "test",
    model_key_file: Path | None = None,
    spend_file: Path | None = None,
) -> str:
    lines = [
        f"profile = {_quote(profile)}",
        "",
        "[listen]",
        'host = "127.0.0.1"',
        f"port = {int(port)}",
    ]
    if ready_file is not None:
        lines.append(f"ready_file = {_quote(str(ready_file))}")
    lines += [
        "",
        "[tls]",
        f"ca = {_quote(str(ca))}",
        f"server_cert = {_quote(str(server_cert))}",
        f"server_key = {_quote(str(server_key))}",
        f"core_client_subject = {_quote(core_subject)}",
        "",
        "[core]",
        f"host = {_quote(core_host)}",
        f"port = {int(core_port)}",
        f"client_cert = {_quote(str(client_cert))}",
        f"client_key = {_quote(str(client_key))}",
        *([f"obo_public_key = {_quote(str(obo_public_key))}"] if obo_public_key is not None else []),
        "",
        "[checkpoints]",
        *(_checkpoint_lines(checkpoints) if checkpoints is not None else ['mode = "memory"']),
        "",
        "[model]",
    ]
    if model_key_file is not None:
        lines += [
            'adapter = "anthropic"',
            f"key_file = {_quote(str(model_key_file))}",
            f"spend_file = {_quote(str(spend_file))}",
        ]
        return "\n".join(lines) + "\n"
    lines += ['adapter = "fake"', f"fake_mode = {_quote(fake_mode)}"]
    if fake_script is not None:
        lines.append(f"fake_script = {_quote(str(fake_script))}")
    return "\n".join(lines) + "\n"


CHECKPOINT_ROLE = "psc_checkpoints"
CHECKPOINT_DATABASE = "psc_checkpoints"
_PASSWORD = re.compile(r"[A-Za-z0-9_-]{16,128}")
_LOOPBACK = frozenset({"localhost", "127.0.0.1", "::1"})


def _checkpoint_lines(cp: dict[str, Any]) -> list[str]:
    """A test-profile PostgreSQL checkpoint store: no TLS (refused outside local/test), a KEK file."""
    return [
        'mode = "postgres"',
        f"host = {_quote(str(cp['host']))}",
        f"port = {int(cp['port'])}",
        f"database = {_quote(CHECKPOINT_DATABASE)}",
        f"user = {_quote(CHECKPOINT_ROLE)}",
        f"password_file = {_quote(str(cp['password_file']))}",
        f"kek_file = {_quote(str(cp['kek_file']))}",
        "ssl = false",
    ]


def _password(path: Path) -> str:
    value = path.read_text(encoding="utf-8").strip()
    if not _PASSWORD.fullmatch(value):
        raise SystemExit("a test password must be 16-128 letters, digits, - or _")
    return value


def init_checkpoints(
    host: str, port: int, admin_user: str, admin_password: str, admin_database: str, role_password: str
) -> None:
    """Creates the checkpoint role (DML only) and database and applies the schema, as an administrator
    would (the same steps as the AI service's own PostgreSQL test fixture). Idempotent."""
    import pg8000.native

    from psc_ai_orchestrator.checkpoint.saver import apply_schema

    if not _PASSWORD.fullmatch(role_password):
        raise SystemExit("a test password must be 16-128 letters, digits, - or _")
    if host not in _LOOPBACK:
        raise SystemExit("init-checkpoints sets up a local test database only (loopback host)")
    conn = pg8000.native.Connection(
        admin_user, host=host, port=port, database=admin_database, password=admin_password
    )
    try:
        if not conn.run("SELECT 1 FROM pg_roles WHERE rolname = :r", r=CHECKPOINT_ROLE):
            conn.run(f"CREATE ROLE {CHECKPOINT_ROLE} LOGIN")
        # An existing role is reset too: no privilege beyond login, and this password.
        conn.run(
            f"ALTER ROLE {CHECKPOINT_ROLE} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION"
            f" NOBYPASSRLS PASSWORD '{role_password}'"
        )
        if not conn.run("SELECT 1 FROM pg_database WHERE datname = :d", d=CHECKPOINT_DATABASE):
            conn.run(f"CREATE DATABASE {CHECKPOINT_DATABASE}")
        conn.run(f"GRANT CONNECT ON DATABASE {CHECKPOINT_DATABASE} TO {CHECKPOINT_ROLE}")
    finally:
        conn.close()
    admin = pg8000.native.Connection(
        admin_user, host=host, port=port, database=CHECKPOINT_DATABASE, password=admin_password
    )
    try:
        admin.run("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
        admin.run(f"GRANT USAGE ON SCHEMA public TO {CHECKPOINT_ROLE}")
        apply_schema(admin, CHECKPOINT_ROLE)
    finally:
        admin.close()


def write_kek(out: Path) -> None:
    """A test KEK file (base64 of 256 random bits), readable only by its owner."""
    from psc_ai_orchestrator.checkpoint.crypto import LocalKek

    fd = os.open(out, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.fchmod(fd, 0o600)  # an existing file keeps its mode through O_TRUNC
    with os.fdopen(fd, "w", encoding="ascii") as f:
        f.write(base64.b64encode(LocalKek.generate()).decode("ascii"))


def main(argv: list[str] | None = None) -> int:
    disable_tracing()
    parser = argparse.ArgumentParser(prog="psc_ai_orchestrator.testing")
    sub = parser.add_subparsers(dest="command", required=True)
    write = sub.add_parser("write-config")
    write.add_argument("--out", type=Path, required=True)
    for name in ("ca", "server-cert", "server-key", "client-cert", "client-key"):
        write.add_argument(f"--{name}", type=Path, required=True)
    write.add_argument("--core-subject", required=True)
    write.add_argument("--core-host", default="localhost")
    write.add_argument("--core-port", type=int, required=True)
    write.add_argument("--port", type=int, default=0)
    write.add_argument("--obo-public-key", type=Path)
    write.add_argument("--ready-file", type=Path)
    write.add_argument("--fake-mode", choices=("scripted", "adversarial"), default="scripted")
    write.add_argument("--fake-script", type=Path)
    write.add_argument("--profile", choices=("test", "local"), default="test")
    write.add_argument("--model-key-file", type=Path)
    write.add_argument("--spend-file", type=Path)
    write.add_argument("--checkpoint-host")
    write.add_argument("--checkpoint-port", type=int)
    write.add_argument("--checkpoint-password-file", type=Path)
    write.add_argument("--checkpoint-kek-file", type=Path)
    init = sub.add_parser("init-checkpoints")
    init.add_argument("--host", required=True)
    init.add_argument("--port", type=int, required=True)
    init.add_argument("--admin-user", required=True)
    init.add_argument("--admin-password-file", type=Path, required=True)
    init.add_argument("--admin-database", required=True)
    init.add_argument("--role-password-file", type=Path, required=True)
    kek = sub.add_parser("write-kek")
    kek.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)
    if args.command == "init-checkpoints":
        init_checkpoints(
            args.host,
            args.port,
            args.admin_user,
            args.admin_password_file.read_text(encoding="utf-8").strip(),
            args.admin_database,
            _password(args.role_password_file),
        )
        return 0
    if args.command == "write-kek":
        write_kek(args.out)
        return 0
    if (args.model_key_file is None) != (args.spend_file is None):
        raise SystemExit("--model-key-file and --spend-file belong together")
    checkpoints = None
    if args.checkpoint_host is not None:
        if (
            args.checkpoint_port is None
            or args.checkpoint_password_file is None
            or args.checkpoint_kek_file is None
        ):
            raise SystemExit(
                "--checkpoint-host needs --checkpoint-port, --checkpoint-password-file and "
                "--checkpoint-kek-file"
            )
        checkpoints = {
            "host": args.checkpoint_host,
            "port": args.checkpoint_port,
            "password_file": args.checkpoint_password_file.resolve(),
            "kek_file": args.checkpoint_kek_file.resolve(),
        }
    args.out.write_text(
        config_text(
            ca=args.ca.resolve(),
            server_cert=args.server_cert.resolve(),
            server_key=args.server_key.resolve(),
            client_cert=args.client_cert.resolve(),
            client_key=args.client_key.resolve(),
            obo_public_key=args.obo_public_key.resolve() if args.obo_public_key else None,
            core_subject=args.core_subject,
            core_host=args.core_host,
            core_port=args.core_port,
            port=args.port,
            ready_file=args.ready_file.resolve() if args.ready_file else None,
            fake_mode=args.fake_mode,
            fake_script=args.fake_script.resolve() if args.fake_script else None,
            checkpoints=checkpoints,
            profile=args.profile,
            model_key_file=args.model_key_file.resolve() if args.model_key_file else None,
            spend_file=args.spend_file.resolve() if args.spend_file else None,
        ),
        encoding="utf-8",
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
