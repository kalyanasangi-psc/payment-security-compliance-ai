"""The service as Core sees it: ``python -I -m psc_ai_orchestrator.server`` in a subprocess, TLS 1.3,
only Core's certificate, the runtime API contract (INTERNAL_TOOL_CONTRACTS §5), and start-up refusals.
This is also the contract the Java end-to-end test relies on (psc_ai_orchestrator.testing)."""

from __future__ import annotations

import http.client
import json
import os
import ssl
import subprocess  # noqa: S404 - starts the service under test
import sys
import threading
import time
import uuid
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path

import pytest
from support.harness import version_of
from support.pki import AI_SUBJECT, CORE_SUBJECT, TestCa
from support.tls_core import tls_core
from support.world import World, build_world

from psc_ai_orchestrator import testing
from psc_ai_orchestrator.orjson_block import MESSAGE as ORJSON_BLOCKED


@dataclass
class Service:
    process: subprocess.Popen[str]
    port: int
    thumbprint: str
    directory: Path
    world: World
    stderr: list[str]

    def context(self, name: str = "core") -> ssl.SSLContext:
        context = ssl.create_default_context(cafile=str(self.directory / "ca.pem"))
        context.minimum_version = ssl.TLSVersion.TLSv1_3
        context.load_cert_chain(
            str(self.directory / f"{name}.crt.pem"), str(self.directory / f"{name}.key.pem")
        )
        return context

    def post(
        self, path: str, body: bytes, *, name: str = "core", headers: dict[str, str] | None = None
    ) -> tuple[int, str, dict[str, object]]:
        conn = http.client.HTTPSConnection("localhost", self.port, context=self.context(name), timeout=10)
        try:
            conn.request(
                "POST", path, body=body, headers={"Content-Type": "application/json", **(headers or {})}
            )
            response = conn.getresponse()
            data = response.read()
            return response.status, response.getheader("Content-Type", ""), json.loads(data) if data else {}
        finally:
            conn.close()

    def status(self, thread: str) -> dict[str, object]:
        conn = http.client.HTTPSConnection("localhost", self.port, context=self.context(), timeout=10)
        try:
            conn.request("GET", f"/internal/runs/{thread}")
            return dict(json.loads(conn.getresponse().read()))
        finally:
            conn.close()


def _write_config(directory: Path, world: World, ca: TestCa, core_port: int, **extra: object) -> Path:
    ca.write(directory, "ca")
    ca.server().write(directory, "server")
    world.ai.write(directory, "ai")
    ca.client(CORE_SUBJECT).write(directory, "core")
    ca.client("CN=stranger,O=PSC Test").write(directory, "stranger")
    TestCa("Rogue").client(CORE_SUBJECT).write(directory, "rogue")
    config = directory / "ai.toml"
    args = [
        "write-config", "--out", str(config), "--ca", str(directory / "ca.pem"),
        "--server-cert", str(directory / "server.crt.pem"), "--server-key", str(directory / "server.key.pem"),
        "--client-cert", str(directory / "ai.crt.pem"), "--client-key", str(directory / "ai.key.pem"),
        "--core-subject", CORE_SUBJECT, "--core-host", "localhost", "--core-port", str(core_port),
        "--ready-file", str(directory / "ai.ready.json"),
    ]  # fmt: skip
    for key, value in extra.items():
        args += [f"--{key.replace('_', '-')}", str(value)]
    assert testing.main(args) == 0
    return config


@pytest.fixture
def service(tmp_path: Path) -> Iterator[Service]:
    world = build_world()
    with tls_core(world.core, world.ca, tmp_path) as (core_port, _):
        config = _write_config(tmp_path, world, world.ca, core_port)
        env = {**os.environ, "LANGSMITH_TRACING": "true", "LANGSMITH_API_KEY": "should-be-ignored"}
        process = subprocess.Popen(  # noqa: S603 - fixed argv
            [sys.executable, "-I", "-m", "psc_ai_orchestrator.server", "--config", str(config)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
        )
        stderr: list[str] = []
        reader = threading.Thread(target=lambda: stderr.extend(process.stderr or []), daemon=True)
        reader.start()
        try:
            assert process.stdout is not None
            line = process.stdout.readline()
            assert line.startswith("PSC_AI_READY "), (line, stderr)
            ready = json.loads(line.split(" ", 1)[1])
            assert json.loads((tmp_path / "ai.ready.json").read_text()) == ready
            yield Service(
                process, ready["port"], ready["clientCertificateThumbprint"], tmp_path, world, stderr
            )
        finally:
            process.terminate()
            process.wait(timeout=20)
            reader.join(timeout=20)
            assert not [line for line in stderr if ORJSON_BLOCKED in line]


def _start_body(
    world: World, graph: str = "validation_gaps", subject: str | None = None
) -> tuple[str, bytes, str]:
    run = world.core.create_run(world.a.version, graph, world.a.manager, subject)
    token = world.core.mint(run)
    body = {
        "threadId": run.thread_id,
        "graph": graph,
        "graphVersion": version_of(graph),
        "assessmentVersionId": world.a.version.version_id,
        "input": {
            "requirementId": subject,
            "evidenceIds": ",".join(sorted(world.core._own_evidence(world.a.version, subject))),
        }
        if subject
        else {
            "evidenceIds": ",".join(
                e.evidence_id
                for e in world.core.evidence.values()
                if e.assessment_id == world.a.version.assessment_id
            )
        },
        "token": token,
    }
    return run.thread_id, json.dumps(body).encode(), token


def _wait(service: Service, thread: str, statuses: set[str]) -> dict[str, object]:
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        status = service.status(thread)
        if status.get("status") in statuses:
            return status
        time.sleep(0.1)
    raise AssertionError(f"run did not reach {statuses}: {status}")


def test_core_starts_resumes_and_cancels_runs(service: Service) -> None:
    world = service.world
    assert service.thumbprint == world.ai.thumbprint
    thread, body, token = _start_body(world)
    status, content_type, answer = service.post("/internal/runs", body)
    assert (status, answer["threadId"]) == (202, thread)
    assert content_type.startswith("application/json")
    _wait(service, thread, {"interrupted"})  # G16 escalations: waits for Core's resume
    assert world.core.runs[thread].status == "interrupted"
    # A repeated start is a conflict (Core never retries; a duplicate must not run twice).
    status, content_type, answer = service.post("/internal/runs", body)
    assert (status, answer["code"]) == (409, "THREAD_EXISTS")
    assert content_type.startswith("application/problem+json")
    # Resume with a fresh token for the new segment.
    run = world.core.runs[thread]
    world.core.resume_run(run)
    resume = json.dumps({"decision": {}, "token": world.core.mint(run)}).encode()
    status, _, answer = service.post(f"/internal/runs/{thread}/resume", resume)
    assert (status, answer["threadId"]) == (202, thread)
    _wait(service, thread, {"completed"})
    # A stop of a segment that no longer runs here: 202 echoing the thread (ADR-0003 amendment 2);
    # malformed stop bodies are refused.
    status, content_type, answer = service.post(f"/internal/runs/{thread}/stop", b'{"segment": 2}')
    assert (status, answer["threadId"], answer["status"]) == (202, thread, "stopped")
    assert content_type.startswith("application/json")
    for payload in (
        b"{}",
        b'{"segment": 0}',
        b'{"segment": "2"}',
        b'{"segment": true}',
        b'{"segment": 2, "x": 1}',
    ):
        got, _, answer = service.post(f"/internal/runs/{thread}/stop", payload)
        assert (got, answer.get("code")) == (400, "INVALID_REQUEST"), payload
    status, _, answer = service.post(f"/internal/runs/{uuid.uuid4()}/stop", b'{"segment": 1}')
    assert status == 202  # an unknown thread: nothing to stop
    status, _, answer = service.post(f"/internal/runs/{thread}/cancel", b"{}")
    assert (status, answer["threadId"]) == (202, thread)
    # The token never appears in the service's logs.
    assert not any(token in line or token.rsplit(".", 1)[1] in line for line in service.stderr)


def test_verification_run_through_the_api(service: Service) -> None:
    thread, body, _ = _start_body(service.world, "verification", "SDS-1.3")
    assert service.post("/internal/runs", body)[0] == 202
    _wait(service, thread, {"completed"})
    assert any(v["requirementId"] == "SDS-1.3" for v in service.world.core.verifications)


def test_malformed_requests_are_refused_with_problem_codes(service: Service) -> None:
    world = service.world
    thread, body, token = _start_body(world)
    start = json.loads(body)
    cases = [
        (b"{not json", 400, "INVALID_JSON"),
        (b'{"threadId":"a","threadId":"b"}', 400, "INVALID_JSON"),
        (json.dumps({**start, "extra": 1}).encode(), 400, "INVALID_REQUEST"),
        (json.dumps({**start, "input": {"note": "free text"}}).encode(), 400, "INVALID_INPUT"),
        (json.dumps({**start, "token": "x"}).encode(), 400, "INVALID_TOKEN"),
        (json.dumps({**start, "threadId": str(uuid.uuid4())}).encode(), 400, "TOKEN_NOT_FOR_RUN"),
        (json.dumps({**start, "graph": "reporting"}).encode(), 400, "GRAPH_NOT_SUPPORTED"),
        (b"{" + b'"x":"' + b"y" * 20_000 + b'"}', 413, "PAYLOAD_TOO_LARGE"),
    ]
    for payload, status, code in cases:
        got, _, answer = service.post("/internal/runs", payload)
        assert (got, answer.get("code")) == (status, code), payload[:60]
        assert token not in json.dumps(answer)
    # A cancel of an unknown thread is a no-op success (§5), and a start after it is refused (1.5d).
    status, _, answer = service.post(f"/internal/runs/{thread}/cancel", b"{}")
    assert (status, answer["threadId"], answer["status"]) == (202, thread, "cancelled")
    status, content_type, answer = service.post("/internal/runs", body)
    assert (status, answer["code"]) == (409, "RUN_CANCELLED")
    assert content_type.startswith("application/problem+json")
    assert service.post("/internal/runs/not-a-uuid/cancel", b"{}")[0] == 404
    got, _, answer = service.post(
        f"/internal/runs/{thread}/cancel", b"{}", headers={"Content-Type": "text/plain"}
    )
    assert answer.get("code") == "UNSUPPORTED_MEDIA_TYPE"


@pytest.mark.parametrize("name", ["stranger", "ai", "rogue"])
def test_only_core_s_certificate_is_served(service: Service, name: str) -> None:
    _, body, _ = _start_body(service.world)
    with pytest.raises((ssl.SSLError, ConnectionError, http.client.HTTPException, OSError)):
        service.post("/internal/runs", body, name=name)


def test_a_client_without_a_certificate_is_refused(service: Service) -> None:
    context = ssl.create_default_context(cafile=str(service.directory / "ca.pem"))
    conn = http.client.HTTPSConnection("localhost", service.port, context=context, timeout=10)
    with pytest.raises((ssl.SSLError, ConnectionError, http.client.HTTPException, OSError)):
        conn.request("POST", "/internal/runs", body=b"{}", headers={"Content-Type": "application/json"})
        conn.getresponse().read()


def test_tls12_is_refused(service: Service) -> None:
    context = service.context()
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.maximum_version = ssl.TLSVersion.TLSv1_2
    conn = http.client.HTTPSConnection("localhost", service.port, context=context, timeout=10)
    with pytest.raises((ssl.SSLError, ConnectionError, OSError)):
        conn.request("GET", f"/internal/runs/{uuid.uuid4()}")
        conn.getresponse().read()


def _refused(config: Path) -> tuple[int, str]:
    result = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-I", "-m", "psc_ai_orchestrator.server", "--config", str(config)],
        capture_output=True, text=True, timeout=60, check=False,
    )  # fmt: skip
    return result.returncode, result.stderr


def test_start_up_refuses_bedrock_and_test_only_settings_in_production(tmp_path: Path) -> None:
    world = build_world()
    config = _write_config(tmp_path, world, world.ca, 9)
    text = config.read_text()
    bedrock = tmp_path / "bedrock.toml"
    bedrock.write_text(text.replace('adapter = "fake"', 'adapter = "bedrock"'))
    code, err = _refused(bedrock)
    assert code == 2 and "B-03" in err
    production = tmp_path / "production.toml"
    production.write_text(text.replace('profile = "test"', 'profile = "production"'))
    code, err = _refused(production)
    assert code == 2 and "obo_public_key" in err
    subject = tmp_path / "subject.toml"
    subject.write_text(text.replace(CORE_SUBJECT, "O=PSC Test"))
    assert _refused(subject)[0] == 2
    assert AI_SUBJECT != CORE_SUBJECT


def test_start_up_refuses_anthropics_api_outside_local_and_without_its_files(tmp_path: Path) -> None:
    world = build_world()
    text = _write_config(tmp_path, world, world.ca, 9).read_text()
    key = tmp_path / "model.key"
    key.write_text("synthetic")
    key.chmod(0o600)
    files = f'key_file = "{key}"\nspend_file = "{tmp_path / "spend.json"}"'
    real = text.replace('adapter = "fake"', f'adapter = "anthropic"\n{files}')

    def refused(name: str, content: str) -> str:
        path = tmp_path / f"{name}.toml"
        path.write_text(content)
        code, err = _refused(path)
        assert code == 2 and "Traceback" not in err, err
        return err

    # A verification key is named, so that the provider is the first reason to refuse.
    production = real.replace('profile = "test"', 'profile = "production"').replace(
        "[core]\n", f'[core]\nobo_public_key = "{key}"\n'
    )
    assert "Anthropic's API" in refused("production", production)
    assert "spend_file" in refused("nofiles", text.replace('adapter = "fake"', 'adapter = "anthropic"'))
    unknown = real.replace('adapter = "anthropic"', 'adapter = "anthropic"\nmodel_id = "claude-other"')
    assert "approved model" in refused("model", unknown)
    above = real.replace('adapter = "anthropic"', 'adapter = "anthropic"\nmonthly_limit_usd = 51')
    refused("limit", above)
    (tmp_path / "spend.json").write_text("{")
    assert "spend_file" in refused("damaged", real)
    (tmp_path / "spend.json").unlink()
    key.chmod(0o644)
    refused("readable", real)


@pytest.mark.parametrize("module", ["psc_ai_orchestrator.server", "psc_ai_orchestrator.testing"])
def test_tracing_sdks_are_switched_off(module: str) -> None:
    code = (
        f"import os, {module}, langchain_core;"
        "from psc_ai_orchestrator.telemetry import disable_tracing, tracing_enabled;"
        "disable_tracing() if 'testing' in __import__('sys').argv[-1] else None;"
        "left = sorted(k for k in os.environ if k.startswith(('LANGSMITH_', 'LANGCHAIN_'))"
        " and os.environ[k] != 'false');"
        "print(tracing_enabled(), left)"
    )
    env = {
        **os.environ,
        "LANGSMITH_TRACING": "true",
        "LANGCHAIN_TRACING_V2": "true",
        "LANGSMITH_API_KEY": "placeholder",
        "LANGCHAIN_API_KEY": "placeholder",
        "LANGSMITH_ENDPOINT": "https://tracing.invalid",
    }
    argv = [sys.executable, "-I", "-c", code, module]
    out = subprocess.run(argv, capture_output=True, text=True, check=True, timeout=60, env=env)  # noqa: S603
    assert out.stdout.strip() == "False []"


def test_a_verification_key_that_is_not_p256_stops_the_service_from_starting(tmp_path: Path) -> None:
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

    world = build_world()
    pem = tmp_path / "core-obo.pem"
    pem.write_bytes(
        Ed25519PrivateKey.generate()
        .public_key()
        .public_bytes(Encoding.PEM, PublicFormat.SubjectPublicKeyInfo)
    )
    config = _write_config(tmp_path, world, world.ca, 9, obo_public_key=pem)
    ended = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-I", "-m", "psc_ai_orchestrator.server", "--config", str(config)],
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )
    assert ended.returncode == 2, ended.stderr
    assert "refusing to start: core.obo_public_key" in ended.stderr
    assert "Traceback" not in ended.stderr
    assert "PSC_AI_READY" not in ended.stdout
