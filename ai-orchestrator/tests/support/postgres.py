"""A real PostgreSQL for the checkpoint tests, started with ``docker run`` from the digest-pinned image
in compose.yaml (the ClamAV fixture's approach). If Docker is unavailable or the database never
answers, the tests FAIL; they are never skipped (TEST_STRATEGY; .claude/rules/testing.md).

The fixture creates the separate checkpoint database and the ``psc_checkpoints`` role with DML only
(the schema is applied by the administrator), mirroring production least privilege.
"""

from __future__ import annotations

import re
import secrets
import shutil
import socket
import subprocess  # noqa: S404 - starts the pinned PostgreSQL container
import time
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path

import pg8000.native

from psc_ai_orchestrator.checkpoint.saver import apply_schema

REPO = Path(__file__).resolve().parents[3]
_IMAGE = re.compile(r"^\s*image:\s*(postgres@sha256:[0-9a-f]{64})\s*$", re.MULTILINE)
READY_SECONDS = 120
ROLE = "psc_checkpoints"
DATABASE = "psc_checkpoints"


def postgres_image() -> str:
    match = _IMAGE.search((REPO / "compose.yaml").read_text(encoding="utf-8"))
    if match is None:
        raise RuntimeError("compose.yaml must pin the postgres image by digest")
    return match.group(1)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


@dataclass(frozen=True)
class Postgres:
    port: int
    admin_password: str
    role_password: str

    def admin(self, database: str = DATABASE) -> pg8000.native.Connection:
        return pg8000.native.Connection(
            "postgres", host="127.0.0.1", port=self.port, database=database, password=self.admin_password
        )

    def service(self) -> pg8000.native.Connection:
        return pg8000.native.Connection(
            ROLE, host="127.0.0.1", port=self.port, database=DATABASE, password=self.role_password
        )


@contextmanager
def running_postgres(fail: object) -> Iterator[Postgres]:
    docker = shutil.which("docker") or "/opt/homebrew/bin/docker"
    if not Path(docker).exists():
        fail("docker is required for the checkpoint tests (not skipped by design)")  # type: ignore[operator]
    port = _free_port()
    # Generated per run; test-only, never stored.
    admin_password = secrets.token_urlsafe(18)
    role_password = secrets.token_urlsafe(18)
    run = subprocess.run(  # noqa: S603 - fixed argv
        [docker, "run", "-d", "--rm", "-p", f"127.0.0.1:{port}:5432",
         "-e", f"POSTGRES_PASSWORD={admin_password}", postgres_image()],
        capture_output=True,
        text=True,
        timeout=600,
        check=False,
    )  # fmt: skip
    if run.returncode != 0:
        fail(f"could not start PostgreSQL: {run.stderr.strip()[:500]}")  # type: ignore[operator]
    container = run.stdout.strip()
    try:
        db = Postgres(port, admin_password, role_password)
        deadline = time.monotonic() + READY_SECONDS
        while True:
            try:
                conn = db.admin("postgres")
                conn.run("SELECT 1")
                break
            except Exception:  # noqa: BLE001 - not ready yet
                if time.monotonic() > deadline:
                    fail(f"PostgreSQL not ready after {READY_SECONDS}s")  # type: ignore[operator]
                time.sleep(1)
        conn.run(f"CREATE ROLE {ROLE} LOGIN PASSWORD '{role_password}'")
        conn.run(f"CREATE DATABASE {DATABASE}")
        conn.run(f"REVOKE ALL ON DATABASE {DATABASE} FROM PUBLIC")
        conn.run(f"GRANT CONNECT ON DATABASE {DATABASE} TO {ROLE}")
        conn.close()
        admin = db.admin()
        admin.run("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
        admin.run(f"GRANT USAGE ON SCHEMA public TO {ROLE}")
        apply_schema(admin, ROLE)
        admin.close()
        yield db
    finally:
        subprocess.run([docker, "kill", container], capture_output=True, timeout=60, check=False)  # noqa: S603


def table_dump(db: Postgres, *, hex_bytes: bool = True) -> dict[str, list[str]]:
    """Every row of every checkpoint table as text, payload bytes included (for at-rest scans).

    Binary values appear decoded as UTF-8 and, with ``hex_bytes``, also as hex. Ciphertext in hex is
    random, so a short forbidden value can occur in it by chance; scans of short values use the
    dump without hex.
    """
    admin = db.admin()
    try:
        tables = [
            r[0]
            for r in admin.run(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename"
            )
        ]
        out: dict[str, list[str]] = {}
        for table in tables:
            rows = admin.run(f"SELECT * FROM {table}")  # noqa: S608 - names from pg_tables
            out[table] = [
                " | ".join(
                    bytes(v).decode("utf-8", "ignore") + (" " + bytes(v).hex() if hex_bytes else "")
                    if isinstance(v, (bytes, bytearray, memoryview))
                    else str(v)
                    for v in row
                )
                for row in rows
            ]
        return out
    finally:
        admin.close()


def thread_ids(db: Postgres) -> list[str]:
    admin = db.admin()
    try:
        return [str(r[0]) for r in admin.run("SELECT thread_id::text FROM ckpt_thread ORDER BY thread_id")]
    finally:
        admin.close()


def plaintexts(db: Postgres, saver: object, threads: list[str]) -> dict[str, list[bytes]]:
    """Every checkpoint, its metadata and every pending write of the given threads (those whose
    keys this saver holds; the session database is shared), decrypted through the saver and
    serialised: the at-rest scan must look at plaintext, not only at ciphertext."""
    present = set(thread_ids(db))
    return {t: list(saver.plaintexts(t)) for t in threads if t in present}  # type: ignore[attr-defined]


def as_text(blobs: list[bytes], errors: str = "ignore") -> str:
    """``errors`` as for ``bytes.decode``: "replace" keeps what separates two values visible."""
    return "\n".join(b.decode("utf-8", errors) for b in blobs)


def plaintext_dump(db: Postgres, saver: object, threads: list[str]) -> dict[str, str]:
    return {t: as_text(blobs) for t, blobs in plaintexts(db, saver, threads).items()}


def plant_control(saver: object, marker: str, in_checkpoint: str = "") -> str:
    """A control thread whose state write carries ``marker`` (positive control for at-rest scans);
    ``in_checkpoint`` stands in the checkpoint itself."""
    import uuid as _uuid

    thread = str(_uuid.uuid4())
    saver.register_thread(thread, str(_uuid.uuid4()), "validation_gaps", "0.4.0", str(_uuid.uuid4()))  # type: ignore[attr-defined]
    checkpoint = {
        "v": 4,
        "id": str(_uuid.uuid1()),
        "ts": "2026-12-09T00:00:00+00:00",
        "channel_values": {"notes": in_checkpoint} if in_checkpoint else {},
        "channel_versions": {},
        "versions_seen": {},
        "updated_channels": None,
    }
    config = saver.put(  # type: ignore[attr-defined]
        {"configurable": {"thread_id": thread, "checkpoint_ns": "", "segment": 1}},
        checkpoint,
        {"source": "loop", "step": 0},
        {},
    )
    saver.put_writes(  # type: ignore[attr-defined]
        {"configurable": {**config["configurable"], "segment": 1}}, [("proposals", [marker])], "control-task"
    )
    return thread
