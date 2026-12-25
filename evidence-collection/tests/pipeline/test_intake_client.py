"""HTTPS intake client with mutual TLS: wire format, refusals, unavailability, certificate checks.

A throwaway CA, server and client certificates are generated at test time with the openssl CLI
into the test's temporary directory (nothing is committed). The server stands in for Core's
pipeline listener: it requires a client certificate from the test CA.
"""

from __future__ import annotations

import json
import shutil
import ssl
import subprocess  # noqa: S404 - openssl with a fixed argv
import threading
from collections.abc import Iterator
from dataclasses import dataclass, field
from datetime import UTC, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import uuid4

import pytest

from psc_evidence.pipeline.intake_client import HttpsCoreCleanups, HttpsCoreIntake, client_context
from psc_evidence.pipeline.ports import (
    Cleaned,
    DlpOutcome,
    DueUpload,
    IntakeRefusedError,
    IntakeUnavailableError,
    RejectionStage,
    Transformation,
    Verdict,
)


def _openssl(*args: str, cwd: Path) -> None:
    binary = shutil.which("openssl")
    if binary is None:
        pytest.fail("openssl is required to generate the test CA (not skipped by design)")
    subprocess.run([binary, *args], cwd=cwd, check=True, capture_output=True, timeout=60)  # noqa: S603


def _ca(directory: Path, name: str) -> None:
    _openssl("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
             "-keyout", f"{name}.key", "-out", f"{name}.crt", "-days", "1", "-subj", f"/CN={name}",
             cwd=directory)  # fmt: skip


def _leaf(directory: Path, ca: str, name: str, subject: str, san: str | None) -> None:
    _openssl("req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
             "-keyout", f"{name}.key", "-out", f"{name}.csr", "-subj", subject, cwd=directory)  # fmt: skip
    extensions = directory / f"{name}.ext"
    extensions.write_text(f"subjectAltName={san}\n" if san else "extendedKeyUsage=clientAuth\n")
    _openssl("x509", "-req", "-in", f"{name}.csr", "-CA", f"{ca}.crt", "-CAkey", f"{ca}.key",
             "-CAcreateserial", "-out", f"{name}.crt", "-days", "1", "-extfile", extensions.name,
             cwd=directory)  # fmt: skip


PROBE = "/internal/evidence/uploads/00000000-0000-0000-0000-000000000000/failed"


@dataclass
class Server:
    port: int
    pki: Path
    requests: list[dict[str, object]] = field(default_factory=list)
    responses: list[tuple[int, dict[str, object]]] = field(default_factory=list)
    probe: tuple[int, dict[str, object]] = (400, {"code": "INVALID_REQUEST"})


@pytest.fixture
def server(tmp_path: Path) -> Iterator[Server]:
    pki = tmp_path / "pki"
    pki.mkdir()
    _ca(pki, "test-ca")
    _ca(pki, "other-ca")
    _leaf(pki, "test-ca", "server", "/CN=localhost", "DNS:localhost")
    _leaf(pki, "test-ca", "dlp", "/CN=dlp/O=psc-pipeline", None)
    _leaf(pki, "other-ca", "rogue", "/CN=dlp/O=psc-pipeline", None)

    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.verify_mode = ssl.CERT_REQUIRED
    context.load_cert_chain(pki / "server.crt", pki / "server.key")
    context.load_verify_locations(pki / "test-ca.crt")
    state = Server(0, pki)

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:  # noqa: N802 - http.server API
            length = int(self.headers.get("Content-Length", "0"))
            if self.path == PROBE:  # as Core: refused before any upload is looked at, not recorded
                self.rfile.read(length)
                self._reply(*state.probe)
                return
            peer = self.connection.getpeercert()  # type: ignore[attr-defined]
            subject = dict(item[0] for item in peer["subject"]) if peer else {}
            state.requests.append(
                {
                    "path": self.path,
                    "contentType": self.headers.get("Content-Type"),
                    "body": json.loads(self.rfile.read(length)),
                    "subject": subject.get("commonName"),
                }
            )
            status, body = (
                state.responses.pop(0) if state.responses else (200, {"stage": "received", "changed": True})
            )
            self._reply(status, body)

        def _reply(self, status: int, body: dict[str, object]) -> None:
            payload = json.dumps(body).encode()
            self.send_response(status)
            self.send_header(
                "Content-Type", "application/problem+json" if status >= 400 else "application/json"
            )
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *_args: object) -> None:
            return

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    httpd.socket = context.wrap_socket(httpd.socket, server_side=True)
    state.port = int(httpd.server_address[1])
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    try:
        yield state
    finally:
        httpd.shutdown()
        httpd.server_close()


def _client(
    server: Server, ca: str = "test-ca", cert: str = "dlp", host: str = "localhost"
) -> HttpsCoreIntake:
    pki = server.pki
    return HttpsCoreIntake(
        host,
        server.port,
        client_context(pki / f"{ca}.crt", pki / f"{cert}.crt", pki / f"{cert}.key"),
        timeout=5,
    )


def test_a_worker_knows_whether_core_accepts_it(server: Server) -> None:
    assert _client(server).accepts_us() and server.requests == []
    assert not _client(server, cert="rogue").accepts_us()  # refused in the TLS handshake
    for answer in (
        (401, {"code": "PIPELINE_UNAUTHENTICATED"}),
        (403, {"code": "PIPELINE_FORBIDDEN"}),
        (503, {"code": "REVOCATION_STATUS_UNAVAILABLE"}),
        (200, {"stage": "failed", "changed": True}),
    ):
        server.probe = answer
        assert not _client(server).accepts_us()


def test_a_new_context_must_verify_the_server_too(server: Server) -> None:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    with pytest.raises(ValueError):
        _client(server).use(context)


def test_operations_use_the_contract_paths_and_bodies(server: Server) -> None:
    client = _client(server)
    upload = uuid4()
    evidence = uuid4()
    at = datetime(2026, 12, 7, 12, 0, tzinfo=UTC)
    server.responses = [(200, {"stage": "received", "changed": True, "evidenceId": None})] * 5 + [
        (200, {"stage": "accepted", "changed": True, "evidenceId": str(evidence)})
    ]
    client.received(upload, "a" * 64, 12)
    client.scanned(upload, "clamav-1.5.1+db.1", Verdict.CLEAN, None)
    client.parsed(upload, "psc-parser-1.0.0", "e" * 64, "a" * 64)
    client.rejected(upload, RejectionStage.DLP, "dlp_prohibited_content", "b" * 64)
    client.failed(upload, "scanner_unavailable")
    result = client.accepted(
        upload,
        Cleaned(
            f"t/{upload}/k",
            "c" * 64,
            "restricted",
            DlpOutcome.REDACTED,
            "1.0.0",
            2,
            ("pan",),
            (Transformation("parse", "psc-parser", "1.0.0", at),),
            original_sha256="d" * 64,
            input_sha256="f" * 64,
        ),
    )
    assert result.evidence_id == evidence and result.changed
    paths = [r["path"] for r in server.requests]
    base = f"/internal/evidence/uploads/{upload}/"
    assert paths == [base + op for op in ("received", "scanned", "parsed", "rejected", "failed", "accepted")]
    bodies = [r["body"] for r in server.requests]
    assert bodies[0] == {"sha256": "a" * 64, "sizeBytes": 12}
    assert bodies[1] == {"scannerVersion": "clamav-1.5.1+db.1", "verdict": "clean", "reason": None}
    assert bodies[2] == {
        "parserVersion": "psc-parser-1.0.0",
        "intermediateSha256": "e" * 64,
        "originalSha256": "a" * 64,
    }
    assert bodies[3] == {"stage": "dlp", "reason": "dlp_prohibited_content", "originalSha256": "b" * 64}
    assert bodies[4] == {"reason": "scanner_unavailable", "handover": False}
    assert bodies[5] == {
        "objectKey": f"t/{upload}/k",
        "integritySha256": "c" * 64,
        "classification": "restricted",
        "dlpOutcome": "redacted",
        "rulesetVersion": "1.0.0",
        "redactionCount": 2,
        "categories": ["pan"],
        "originalSha256": "d" * 64,
        "inputSha256": "f" * 64,
        "transformations": [
            {"step": "parse", "tool": "psc-parser", "version": "1.0.0", "at": "2026-12-07T12:00:00Z"}
        ],
    }
    assert {r["subject"] for r in server.requests} == {"dlp"}
    assert {r["contentType"] for r in server.requests} == {"application/json"}
    assert not any("tenant" in json.dumps(b).lower() for b in bodies)


def _cleanups(server: Server) -> HttpsCoreCleanups:
    pki = server.pki
    context = client_context(pki / "test-ca.crt", pki / "dlp.crt", pki / "dlp.key")
    return HttpsCoreCleanups("localhost", server.port, context, timeout=5)


def test_the_sweepers_operations(server: Server) -> None:
    upload = uuid4()
    server.responses = [
        (200, {"uploads": [{"uploadId": str(upload), "objectKey": f"t/{upload}/k"}]}),
        (200, {"changed": True}),
        (200, {"changed": False}),
        (409, {"code": "CLEANUP_NOT_CLAIMED"}),
    ]
    client = _cleanups(server)
    assert client.due(50) == [DueUpload(upload, f"t/{upload}/k")]
    assert client.cleaned(upload) is True and client.cleaned(upload) is False
    with pytest.raises(IntakeRefusedError):
        client.cleaned(upload)
    assert [(r["path"], r["body"]) for r in server.requests[:2]] == [
        ("/internal/evidence/cleanups/claim", {"limit": 50}),
        (f"/internal/evidence/uploads/{upload}/cleaned", {}),
    ]


@pytest.mark.parametrize(
    "answer",
    [{}, {"uploads": None}, {"uploads": [1]}, {"uploads": [{"uploadId": "x", "objectKey": "k"}]},
     {"uploads": [{"uploadId": str(uuid4()), "objectKey": 1}]}],
)  # fmt: skip
def test_malformed_sweep_answers_are_unavailable(server: Server, answer: dict[str, object]) -> None:
    server.responses = [(200, answer), (200, answer)]
    with pytest.raises(IntakeUnavailableError):
        _cleanups(server).due(1)
    with pytest.raises(IntakeUnavailableError):
        _cleanups(server).cleaned(uuid4())


def test_refusals_carry_the_core_code(server: Server) -> None:
    server.responses = [
        (409, {"code": "STAGE_ORDER", "status": 409}),
        (404, {"code": "UNKNOWN_UPLOAD", "status": 404}),
        (403, {"code": "PIPELINE_IDENTITY_NOT_ALLOWED", "status": 403}),
    ]
    client = _client(server)
    for expected in ("STAGE_ORDER", "UNKNOWN_UPLOAD", "PIPELINE_IDENTITY_NOT_ALLOWED"):
        with pytest.raises(IntakeRefusedError) as refused:
            client.parsed(uuid4(), "psc-parser-1.0.0", "e" * 64, "a" * 64)
        assert refused.value.code == expected


@pytest.mark.parametrize("status", [500, 503, 429, 408, 425])
def test_server_errors_are_unavailable(server: Server, status: int) -> None:
    server.responses = [(status, {"code": "X"})]
    with pytest.raises(IntakeUnavailableError):
        _client(server).failed(uuid4(), "internal_error")


@pytest.mark.parametrize("status", [400, 403, 404, 409])
def test_4xx_without_a_problem_code_is_unavailable(server: Server, status: int) -> None:
    server.responses = [(status, {})]  # a proxy or gateway, not Core
    with pytest.raises(IntakeUnavailableError):
        _client(server).failed(uuid4(), "internal_error")


def test_malformed_success_is_unavailable(server: Server) -> None:
    server.responses = [(200, {"nope": 1})]
    with pytest.raises(IntakeUnavailableError):
        _client(server).failed(uuid4(), "internal_error")


def test_server_from_another_ca_is_refused(server: Server) -> None:
    with pytest.raises(IntakeUnavailableError):
        _client(server, ca="other-ca").failed(uuid4(), "internal_error")
    assert server.requests == []


def test_host_name_is_checked(server: Server) -> None:
    pki = server.pki
    context = client_context(pki / "test-ca.crt", pki / "dlp.crt", pki / "dlp.key")
    with pytest.raises(IntakeUnavailableError):
        HttpsCoreIntake("127.0.0.1", server.port, context, timeout=2).failed(uuid4(), "internal_error")


def test_client_certificate_from_another_ca_is_refused_by_the_server(server: Server) -> None:
    with pytest.raises(IntakeUnavailableError):
        _client(server, cert="rogue").failed(uuid4(), "internal_error")
    assert server.requests == []


def test_unverified_context_is_rejected(server: Server) -> None:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with pytest.raises(ValueError, match="server verification"):
        HttpsCoreIntake("localhost", server.port, context)


def test_a_lock_conflict_is_retried_not_final(server: Server) -> None:
    server.responses = [(409, {"code": "CONCURRENT_UPDATE", "status": 409})]
    with pytest.raises(IntakeUnavailableError):
        _client(server).failed(uuid4(), "scanner_unavailable")
