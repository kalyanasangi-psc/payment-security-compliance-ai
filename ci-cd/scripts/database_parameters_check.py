#!/usr/bin/env python3
"""Tries the database settings of infrastructure/policies/database on a real PostgreSQL (ADR-0024 rev 5).

Starts the PostgreSQL image of compose.yaml with every setting that plain PostgreSQL knows, and checks that

- the server is the version the settings are written for, and takes each name and value;
- a failing statement, a slow one, a parameter and a deadlock leave no value in the server's log;
- connections, refused logins and lines of level LOG (as pgaudit writes) still appear there.

Left out, because only RDS has them: the rds.* settings, pgaudit and its settings. So this does not show that RDS
takes the list. Needs docker. The container is removed at the end. Synthetic values only.
Usage: database_parameters_check.py [docker]
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
import time
import uuid
from collections.abc import Callable
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SETTINGS = ROOT / "infrastructure" / "policies" / "database" / "parameters.json"
CORE_TESTS = ROOT / "backend" / "src" / "test" / "java" / "com" / "psc" / "core" / "support" / "Containers.java"
# Stands for a customer's value. It must never reach the log.
MARKER = "psc-marker-4b1d"
RDS_ONLY = re.compile(r"^(rds\.|pgaudit\.|shared_preload_libraries$)")

Run = Callable[..., "subprocess.CompletedProcess[str]"]


def split(parameters: dict[str, str]) -> tuple[dict[str, str], list[str]]:
    """The settings plain PostgreSQL knows, and the names it does not."""
    plain = {name: value for name, value in parameters.items() if not RDS_ONLY.match(name)}
    return plain, sorted(set(parameters) - set(plain))


def log_problems(log: str) -> list[str]:
    problems = [f"the log holds a value of a statement: {line}" for line in log.splitlines() if MARKER in line]
    for wanted, meaning in (
        ("connection authorized", "connections are not logged"),
        ("disconnection:", "ends of connections are not logged"),
        ("password authentication failed", "refused logins are not logged"),
        ("duplicate key value", "the test of the second line of defence did not log its error"),
        ("$1::text", "the test of the second line of defence did not log its slow statement"),
        ("audit line", "lines of level LOG are not logged, so pgaudit's would be lost"),
    ):
        if wanted not in log:
            problems.append(meaning)
    return problems


def image() -> str:
    """The one PostgreSQL that the local environment, Core's tests and this check use."""
    found = re.findall(r"^\s*image: (postgres@sha256:[0-9a-f]{64})$", (ROOT / "compose.yaml").read_text(), re.M)
    if len(found) != 1 or re.findall(r'"(postgres@sha256:[0-9a-f]{64})"', CORE_TESTS.read_text()) != found:
        raise SystemExit("database settings: compose.yaml and Containers.java must name the same PostgreSQL image by digest")
    return found[0]


def provoke(sql: Run, feed: Run, name: str, docker: str) -> list[str]:
    """Statements whose values must not be logged. Returns those that did not fail as expected."""
    problems = []
    for statement, state in (
        (f"SELECT '{MARKER}'::integer", "22P02"),
        (f"INSERT INTO t VALUES (1, '{MARKER}'), (1, '{MARKER}')", "23505"),  # noqa: S608 - fixed text
        (f"SELEC '{MARKER}'", "42601"),
        (f"DO $$ BEGIN RAISE WARNING '{MARKER}'; RAISE EXCEPTION '{MARKER}'; END $$", "P0001"),
    ):
        if state not in sql("-v", "VERBOSITY=sqlstate", "-c", statement).stderr:
            problems.append(f"{statement!r} did not fail with {state}")
    if sql("-c", f"SELECT pg_sleep(0.2), '{MARKER}'").returncode:
        problems.append("the slow statement failed")
    if "22P02" not in feed(f"SELECT $1::integer \\bind '{MARKER}' \\g").stderr:
        problems.append("the bound parameter did not fail with 22P02")
    # The second line of defence: even with errors and slow statements logged, no detail and no parameter.
    session = "SET log_min_messages = error; SET log_min_duration_statement = 0;\n"
    twice = f"INSERT INTO t SELECT 1, $1 FROM generate_series(1, 2) \\bind '{MARKER}' \\g"  # noqa: S608 - fixed text
    if "23505" not in feed(session + twice).stderr:
        problems.append("the double key did not fail with 23505")
    if feed(f"{session}SELECT $1::text \\bind '{MARKER}' \\g").returncode:
        problems.append("the slow statement with a parameter failed")
    # Two sessions lock two rows in opposite order; PostgreSQL ends one of them and could log both statements.
    sql("-c", f"INSERT INTO t VALUES (1, '{MARKER}'), (2, '{MARKER}')")  # noqa: S608 - fixed text
    base = [docker, "exec", name, "psql", "-U", "postgres", "-v", "VERBOSITY=sqlstate"]
    update = f"UPDATE t SET v = '{MARKER}' WHERE id = "  # noqa: S608 - fixed text
    sessions = []
    for first, second in ((1, 2), (2, 1)):
        command = [*base, "-c", f"BEGIN; {update}{first}; SELECT pg_sleep(1); {update}{second}; COMMIT"]
        sessions.append(subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True))  # noqa: S603
    if sum("40P01" in session.communicate(timeout=30)[1] for session in sessions) != 1:
        problems.append("the deadlock did not happen")
    sql("-c", "DO $$ BEGIN RAISE LOG 'audit line'; END $$")
    wrong = [docker, "exec", "-e", "PGPASSWORD=wrong", name, "psql", "-h", "127.0.0.1", "-U", "refused", "-c", "SELECT 1"]
    refused = subprocess.run(wrong, capture_output=True, text=True, timeout=30)  # noqa: S603 - no shell
    if refused.returncode == 0:
        problems.append("a wrong password was accepted")
    return problems


def check(docker: str) -> list[str]:
    settings = json.loads(SETTINGS.read_text(encoding="utf-8"))
    plain, _ = split(settings["parameters"])
    name = f"psc-database-settings-{uuid.uuid4().hex[:12]}"

    def run(*arguments: str, timeout: int = 60) -> subprocess.CompletedProcess[str]:
        command = [docker, *arguments]
        return subprocess.run(command, capture_output=True, text=True, timeout=timeout)  # noqa: S603 - no shell

    def sql(*arguments: str) -> subprocess.CompletedProcess[str]:
        return run("exec", name, "psql", "-U", "postgres", "-X", "-A", "-t", *arguments)

    def feed(text: str) -> subprocess.CompletedProcess[str]:
        # psql takes a bound parameter from its input only, not from -c.
        command = [
            docker,
            "exec",
            "-i",
            name,
            "psql",
            "-U",
            "postgres",
            "-X",
            "-v",
            "VERBOSITY=sqlstate",
            "-v",
            "ON_ERROR_STOP=1",
        ]
        return subprocess.run(command, input=text, capture_output=True, text=True, timeout=60)  # noqa: S603 - no shell

    options = [part for key, value in sorted(plain.items()) for part in ("-c", f"{key}={value}")]
    # Every address has to give a password, or the image would trust its own.
    access = ["-e", "POSTGRES_PASSWORD=synthetic-only", "-e", "POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256"]
    started = run("run", "-d", "--name", name, "--network", "none", *access, image(), *options, timeout=300)
    try:
        if started.returncode:
            return [f"the container did not start: {started.stderr.strip()}"]
        for _ in range(60):
            # The image starts a first server for its setup, which listens on the socket only.
            if run("exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "postgres").returncode == 0:
                break
            if run("inspect", "-f", "{{.State.Running}}", name).stdout.strip() != "true":
                return [f"PostgreSQL refused the settings: {run('logs', name).stderr.strip()[-500:]}"]
            time.sleep(0.5)
        else:
            return ["PostgreSQL did not become ready"]
        problems = []
        version = sql("-c", "SHOW server_version").stdout.split(" ")[0].strip()
        if version != settings["engine_version"] or settings["family"] != f"postgres{version.split('.')[0]}":
            problems.append(f"the settings are for {settings['engine_version']}, the tests use {version}")
        for key, value in sorted(plain.items()):
            query = f"SELECT source, setting IN ('{value}', CASE '{value}' WHEN '1' THEN 'on' WHEN '0' THEN 'off' END)"  # noqa: S608 - reviewed values
            if (got := sql("-c", f"{query} FROM pg_settings WHERE name = '{key}'").stdout.strip()) != "command line|t":
                problems.append(f"{key}: the server does not run with {value} ({got})")
        if sql("-c", "CREATE TABLE t (id integer PRIMARY KEY, v text)", "-c", "CREATE ROLE refused LOGIN").returncode:
            problems.append("the test table could not be made")
        problems += provoke(sql, feed, name, docker)
        return problems + log_problems(run("logs", name).stderr)
    finally:
        run("rm", "-f", "-v", name)


def main(argv: list[str]) -> int:
    problems = check(argv[1] if len(argv) > 1 else "docker")
    for problem in problems:
        print(f"database settings: {problem}", file=sys.stderr)
    if problems:
        return 1
    plain, skipped = split(json.loads(SETTINGS.read_text(encoding="utf-8"))["parameters"])
    print(f"database settings: {len(plain)} tried on PostgreSQL, no value in its log; not tried, RDS only: {', '.join(skipped)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
