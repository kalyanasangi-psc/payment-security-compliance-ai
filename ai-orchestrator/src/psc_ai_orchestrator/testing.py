"""Test-profile configuration for end-to-end tests that start the AI service as a subprocess.

Writes a ``profile = "test"`` TOML with in-memory checkpoints and the fake model; the service refuses
both outside the local and test profiles, so this file cannot configure a production service::

    python -I -m psc_ai_orchestrator.testing write-config --out <dir>/ai.toml \\
        --ca <ca.pem> --server-cert <server.crt.pem> --server-key <server.key.pem> \\
        --client-cert <ai.crt.pem> --client-key <ai.key.pem> \\
        --core-subject "CN=psc-core,O=PSC Test" --core-host localhost --core-port <tool listener port> \\
        [--port 0] [--ready-file <dir>/ai.ready.json]
        [--fake-mode scripted|adversarial] [--fake-script <json>]

    python -I -m psc_ai_orchestrator.server --config <dir>/ai.toml

The server prints ``PSC_AI_READY {"port": ..., "clientCertificateThumbprint": ...}`` (and writes the
JSON to the ready file) once it listens.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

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
) -> str:
    lines = [
        'profile = "test"',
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
        "",
        "[checkpoints]",
        'mode = "memory"',
        "",
        "[model]",
        'adapter = "fake"',
        f"fake_mode = {_quote(fake_mode)}",
    ]
    if fake_script is not None:
        lines.append(f"fake_script = {_quote(str(fake_script))}")
    return "\n".join(lines) + "\n"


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
    write.add_argument("--ready-file", type=Path)
    write.add_argument("--fake-mode", choices=("scripted", "adversarial"), default="scripted")
    write.add_argument("--fake-script", type=Path)
    args = parser.parse_args(argv)
    args.out.write_text(
        config_text(
            ca=args.ca.resolve(),
            server_cert=args.server_cert.resolve(),
            server_key=args.server_key.resolve(),
            client_cert=args.client_cert.resolve(),
            client_key=args.client_key.resolve(),
            core_subject=args.core_subject,
            core_host=args.core_host,
            core_port=args.core_port,
            port=args.port,
            ready_file=args.ready_file.resolve() if args.ready_file else None,
            fake_mode=args.fake_mode,
            fake_script=args.fake_script.resolve() if args.fake_script else None,
        ),
        encoding="utf-8",
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
