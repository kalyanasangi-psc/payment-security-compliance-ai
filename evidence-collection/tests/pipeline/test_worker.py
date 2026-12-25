"""The worker's start (ADR-0010 amendment 11): which settings it refuses, and one real run per task."""

from __future__ import annotations

import os
import signal
import subprocess  # noqa: S404 - runs the worker itself
import sys
import time
from pathlib import Path
from typing import Any
from uuid import uuid4

import pytest
from aws_emulator import ACCOUNT, REGION, Aws
from conftest import Clamd
from test_intake_client import Server, server  # noqa: F401 - the fixture

from psc_evidence.pipeline import worker
from psc_evidence.pipeline.aws_parser import FargateParser
from psc_evidence.pipeline.ports import QueueUnavailableError, Stage
from psc_evidence.pipeline.worker import Settings, SettingsError, run_stage, stage_consumer


def _env(aws: Aws, server: Server, clamd_port: int = 3310) -> dict[str, str]:  # noqa: F811
    urls = {f"PSC_QUEUE_URL_{q.upper().replace('-', '_')}": url for q, url in aws.queues.items()}
    cell = aws.buckets["quarantine"].split("-quarantine")[0]
    return urls | {
        "PSC_PARSER_CLUSTER": f"arn:aws:ecs:{REGION}:{ACCOUNT}:cluster/{cell}-parser",
        "PSC_PARSER_TASK_DEFINITION": f"arn:aws:ecs:{REGION}:{ACCOUNT}:task-definition/{cell}-parser:7",
        "PSC_PARSER_SUBNETS": "subnet-0123456789abcdef0,subnet-0123abcd",
        "PSC_PARSER_SECURITY_GROUP": "sg-0123456789abcdef0",
        "PSC_AWS_REGION": REGION,
        "PSC_AWS_ACCOUNT_ID": ACCOUNT,
        **{f"PSC_{kind.upper()}_BUCKET": name for kind, name in aws.buckets.items()},
        "PSC_TENANT_KEYS_FILE": str(aws.keys_file),
        "PSC_CORE_HOST": "localhost",
        "PSC_CORE_PORT": str(server.port),
        "PSC_CORE_CA_FILE": str(server.pki / "test-ca.crt"),
        "PSC_CORE_CERT_FILE": str(server.pki / "dlp.crt"),
        "PSC_CORE_KEY_FILE": str(server.pki / "dlp.key"),
        "PSC_CLAMD_HOST": "127.0.0.1",
        "PSC_CLAMD_PORT": str(clamd_port),
    }


_COMMON = ["PSC_AWS_REGION", "PSC_AWS_ACCOUNT_ID", "PSC_QUARANTINE_BUCKET", "PSC_CORE_HOST", "PSC_CORE_PORT",
           "PSC_CORE_CA_FILE", "PSC_CORE_CERT_FILE", "PSC_CORE_KEY_FILE"]  # fmt: skip
_NEEDED = {
    Stage.SCAN: [*_COMMON, "PSC_CLAMD_HOST", "PSC_CLAMD_PORT", "PSC_QUEUE_URL_SCAN", "PSC_QUEUE_URL_PARSE",
                 "PSC_QUEUE_URL_SCAN_DEAD"],
    Stage.PARSE: [*_COMMON, "PSC_INTERMEDIATE_BUCKET", "PSC_PARSER_CLUSTER", "PSC_PARSER_TASK_DEFINITION",
                  "PSC_PARSER_SUBNETS", "PSC_PARSER_SECURITY_GROUP", "PSC_QUEUE_URL_PARSE",
                  "PSC_QUEUE_URL_DLP", "PSC_QUEUE_URL_PARSE_DEAD"],
    Stage.DLP: [*_COMMON, "PSC_INTERMEDIATE_BUCKET", "PSC_EVIDENCE_BUCKET", "PSC_TENANT_KEYS_FILE",
                "PSC_QUEUE_URL_DLP", "PSC_QUEUE_URL_DLP_DEAD"],
}  # fmt: skip


@pytest.mark.parametrize("stage", list(_NEEDED))
def test_a_stage_needs_its_own_settings_and_no_others(aws: Aws, server: Server, stage: Stage) -> None:  # noqa: F811
    full = _env(aws, server)
    own = {name: full[name] for name in _NEEDED[stage]}
    stage_consumer(Settings(own, aws.url), stage)
    for name in own:
        for value in ({}, {name: ""}, {name: own[name] + "\n"}):
            env = {k: v for k, v in own.items() if k != name} | value
            with pytest.raises(SettingsError, match=name):
                stage_consumer(Settings(env, aws.url), stage)


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("PSC_QUARANTINE_BUCKET", "psc-cell-1-dev-evidence-eu-central-1-x"),  # mixed up
        ("PSC_QUARANTINE_BUCKET", "psc-cell-1-dev-quarantine-eu-west-1-x"),
        (
            "PSC_QUEUE_URL_SCAN",
            "https://sqs.eu-central-1.amazonaws.com/000000000000/psc-cell-1-dev-ingest-scan",
        ),
        ("PSC_QUEUE_URL_SCAN", "https://elsewhere.invalid/123456789012/psc-cell-1-dev-ingest-scan"),
        (
            "PSC_QUEUE_URL_PARSE",
            "https://sqs.eu-central-1.amazonaws.com/123456789012/psc-cell-1-dev-ingest-dlp",
        ),
        ("PSC_CORE_PORT", "70000"),
        ("PSC_CORE_HOST", "core/x"),
        ("PSC_CORE_CA_FILE", "relative.pem"),
        ("PSC_AWS_REGION", "eu-central-1.elsewhere"),
    ],
)
def test_wrong_values_are_refused(aws: Aws, server: Server, name: str, value: str) -> None:  # noqa: F811
    with pytest.raises(SettingsError, match=name):
        stage_consumer(Settings(_env(aws, server) | {name: value}, aws.url), Stage.SCAN)


@pytest.mark.parametrize(
    ("name", "value"),
    [
        ("PSC_PARSER_CLUSTER", f"arn:aws:ecs:{REGION}:000000000000:cluster/{{cell}}-parser"),
        ("PSC_PARSER_CLUSTER", f"arn:aws:ecs:{REGION}:{ACCOUNT}:cluster/psc-cell-999-dev-parser"),
        ("PSC_PARSER_CLUSTER", f"arn:aws:ecs:{REGION}:{ACCOUNT}:cluster/{{cell}}-other"),
        ("PSC_PARSER_TASK_DEFINITION", f"arn:aws:ecs:{REGION}:{ACCOUNT}:task-definition/{{cell}}-parser"),
        ("PSC_PARSER_TASK_DEFINITION", f"arn:aws:ecs:eu-west-1:{ACCOUNT}:task-definition/{{cell}}-parser:1"),
        ("PSC_PARSER_SUBNETS", "subnet-0123abcd,subnet-0123abcd"),
        ("PSC_PARSER_SUBNETS", "subnet-0123abcd,"),
        ("PSC_PARSER_SUBNETS", ",".join(f"subnet-{n:08x}" for n in range(17))),
        ("PSC_PARSER_SECURITY_GROUP", "sg-0123abcd,sg-0123abce"),
    ],
)
def test_wrong_parser_settings_are_refused(aws: Aws, server: Server, name: str, value: str) -> None:  # noqa: F811
    env = _env(aws, server)
    cell = aws.buckets["quarantine"].split("-quarantine")[0]
    with pytest.raises(SettingsError, match=name):
        stage_consumer(Settings(env | {name: value.format(cell=cell)}, aws.url), Stage.PARSE)


def test_the_dlp_worker_needs_a_memory_limit(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    set_to: list[Any] = []
    monkeypatch.setattr(worker.resource, "setrlimit", lambda kind, limits: set_to.append((kind, limits)))
    limit = tmp_path / "memory.max"
    for text in (None, "max\n", ""):
        if text is not None:
            limit.write_text(text)
        with pytest.raises(SettingsError, match="memory limit"):
            worker.limit_memory(limit)
    limit.write_text("1000\n")
    worker.limit_memory(limit)
    assert set_to == [(worker.resource.RLIMIT_AS, (900, 900))]


@pytest.mark.skipif(sys.platform != "linux", reason="macOS refuses RLIMIT_AS")
def test_too_much_memory_is_an_error_and_not_the_end(tmp_path: Path) -> None:
    (tmp_path / "memory.max").write_text(str(1024**3))
    code = (
        "import sys, pathlib; from psc_evidence.pipeline.worker import limit_memory\n"
        "limit_memory(pathlib.Path(sys.argv[1]))\n"
        "try: x = bytearray(2 * 1024**3)\n"
        "except MemoryError: print('refused')"
    )
    done = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-I", "-c", code, str(tmp_path / "memory.max")], capture_output=True, text=True
    )
    assert done.stdout == "refused\n", done.stderr


def test_a_missing_setting_stops_the_start(
    aws: Aws,
    server: Server,  # noqa: F811
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    env = _env(aws, server) | {"PSC_PARSER_CLUSTER": ""}
    for name, value in env.items():
        monkeypatch.setenv(name, value)
    assert worker.main(["--stage", "parse", "--emulator", aws.url]) == 2
    assert capsys.readouterr().err == "cannot start: PSC_PARSER_CLUSTER is missing or malformed\n"


def test_the_parse_worker_starts_tasks_and_parses_nothing_itself(aws: Aws, server: Server) -> None:  # noqa: F811
    consumer, ready = stage_consumer(Settings(_env(aws, server), aws.url), Stage.PARSE)
    p: Any = consumer._pipeline
    assert isinstance(p.parser, FargateParser) and ready()
    with pytest.raises(PermissionError):
        p.evidence.put("a", b"", "")
    for other in (p.scanner, p.intakes.scanner, p.intakes.dlp):
        with pytest.raises(PermissionError):
            other.failed()
    assert set(p.queue._urls) == {"dlp", "parse-dead"}
    scan, _ = stage_consumer(Settings(_env(aws, server), aws.url), Stage.SCAN)
    parser: Any = scan._pipeline.parser
    with pytest.raises(PermissionError):
        parser.parse(None)


@pytest.mark.parametrize(
    "url", ["http://10.0.0.1:5000", "https://127.0.0.1:1", "http://127.0.0.1.evil.test", ""]
)
def test_an_emulator_elsewhere_is_refused(url: str) -> None:
    with pytest.raises(SettingsError, match="--emulator"):
        Settings({"PSC_AWS_REGION": REGION, "PSC_AWS_ACCOUNT_ID": ACCOUNT}, url)


def test_a_stage_cannot_use_what_is_not_its_own(aws: Aws, server: Server) -> None:  # noqa: F811
    consumer, _ = stage_consumer(Settings(_env(aws, server), aws.url), Stage.SCAN)
    p: Any = consumer._pipeline
    for use in (lambda: p.evidence.put, lambda: p.intermediate.get, lambda: p.intakes.dlp.accepted):
        with pytest.raises(PermissionError):
            use()


def test_buckets_and_queues_of_two_cells_are_refused(aws: Aws, server: Server) -> None:  # noqa: F811
    env = _env(aws, server)
    for other in ("psc-cell-999-dev-", "psc-cell-1-prod-"):
        url = aws.url + f"/{ACCOUNT}/{other}ingest-parse"
        with pytest.raises(SettingsError, match="PSC_QUEUE_URL_PARSE belongs to another cell|PSC_QUEUE_URL_"):
            stage_consumer(Settings(env | {"PSC_QUEUE_URL_PARSE": url}, aws.url), Stage.SCAN)


def test_a_stage_is_ready_only_with_all_it_needs(aws: Aws, server: Server, clamd: Clamd) -> None:  # noqa: F811
    port = clamd.scanner._address[1]
    _, ready = stage_consumer(Settings(_env(aws, server, port), aws.url), Stage.SCAN)
    assert ready()
    _, no_scanner = stage_consumer(Settings(_env(aws, server, 9), aws.url), Stage.SCAN)
    assert not no_scanner()
    _, no_core = stage_consumer(
        Settings(_env(aws, server, port) | {"PSC_CORE_PORT": "9"}, aws.url), Stage.SCAN
    )
    assert not no_core()
    _, dlp_ready = stage_consumer(Settings(_env(aws, server), aws.url), Stage.DLP)
    assert not dlp_ready()  # no tenant has a key
    aws.add_tenant(uuid4())
    assert dlp_ready()
    aws.keys_file.write_text("{")
    assert not dlp_ready()
    assert server.requests == []


def test_a_renewed_certificate_is_taken_and_a_refused_one_stops_the_work(
    aws: Aws,
    server: Server,  # noqa: F811
) -> None:
    env = _env(aws, server)
    aws.add_tenant(uuid4())
    _, ready = stage_consumer(Settings(env, aws.url), Stage.DLP)
    server.probe = (403, {"code": "PIPELINE_FORBIDDEN"})
    assert not ready()
    server.probe = (400, {"code": "INVALID_REQUEST"})
    certificate, key = Path(env["PSC_CORE_CERT_FILE"]), Path(env["PSC_CORE_KEY_FILE"])
    good = certificate.read_bytes(), key.read_bytes()
    certificate.write_bytes((server.pki / "rogue.crt").read_bytes())
    assert not ready()  # certificate and key do not match
    key.write_bytes((server.pki / "rogue.key").read_bytes())
    assert not ready()  # Core does not know the issuer
    certificate.write_bytes(good[0])
    key.write_bytes(good[1])
    assert ready()


def test_old_tasks_are_stopped_even_with_an_unusable_certificate(
    aws: Aws,
    server: Server,  # noqa: F811
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    env, looks = _env(aws, server), []
    _, ready = stage_consumer(Settings(env, aws.url), Stage.PARSE)
    monkeypatch.setattr(FargateParser, "stop_old_tasks", lambda _self: looks.append(1))
    Path(env["PSC_CORE_CERT_FILE"]).write_bytes((server.pki / "rogue.crt").read_bytes())
    assert not ready() and looks == [1]


class _Stop:
    """Records the pauses instead of making them."""

    def __init__(self) -> None:
        self.pauses, self.stopped = list[float](), False

    def is_set(self) -> bool:
        return self.stopped

    def wait(self, seconds: float) -> None:
        self.pauses.append(seconds)


def test_no_message_is_taken_while_a_dependency_is_away() -> None:
    stop, order = _Stop(), list[str]()
    answers = iter([False, False, True, True])

    class Queue:
        trouble: str | None = None

        def poll(self) -> bool:
            order.append("poll")
            if order.count("poll") == 1:
                raise QueueUnavailableError("down")  # goes on after a pause
            stop.stopped = True
            return True

    def ready() -> bool:
        order.append("ready")
        return next(answers)

    run_stage(Queue(), ready, stop)  # type: ignore[arg-type]
    assert order == ["ready", "ready", "ready", "poll", "ready", "poll"]
    assert stop.pauses == [5.0] * 3


@pytest.mark.parametrize(
    ("troubles", "pauses"),
    [
        (["platform"] * 9 + [None, "platform"], [5, 10, 20, 40, 80, 160, 300, 300, 300, 5]),
        (["a", "b", "a", "b"], [5, 10, 10, 10]),
        (["a", "b", "c", "d", "e", "f"], [5, 10, 20, 40, 60, 60]),
        (["a"] * 6, [5] * 6),  # one tenant's files do not hold up the others for long
        (["a", "a", "platform"], [5, 5, 20]),
    ],
)
def test_failures_in_a_row_slow_the_worker_down(
    caplog: pytest.LogCaptureFixture, troubles: list[str | None], pauses: list[float]
) -> None:
    stop, left = _Stop(), list(troubles)

    class Queue:
        trouble: str | None = None

        def poll(self) -> bool:
            self.trouble = left.pop(0)
            stop.stopped = not left
            return True

    run_stage(Queue(), lambda: True, stop)  # type: ignore[arg-type]
    assert stop.pauses == pauses
    assert caplog.text.count("ALERT three messages in a row failed") == 1


def test_logs_name_exceptions_but_not_their_text() -> None:
    program = (
        "import logging, threading; from psc_evidence.pipeline import worker as w; w._log_safely()\n"
        "try: raise ValueError('secret-arn')\n"
        "except ValueError: logging.getLogger('x').error('failed', exc_info=True)\n"
        "logging.getLogger('botocore.credentials').warning('secret-arn')\n"
        "t = threading.Thread(target=lambda: int('secret-arn')); t.start(); t.join()\n"
        "raise RuntimeError('secret-arn')\n"
    )
    done = subprocess.run([sys.executable, "-I", "-c", program], capture_output=True, text=True)  # noqa: S603
    assert done.returncode == 1 and "secret-arn" not in done.stderr + done.stdout
    for text in ("failed\n(ValueError)", "thread ended: ValueError", "worker ended: RuntimeError"):
        assert text in done.stderr


def _start(env: dict[str, str], *arguments: str) -> subprocess.Popen[str]:
    command = [sys.executable, "-I", "-m", "psc_evidence.pipeline.worker", *arguments]
    path = {"PATH": os.environ["PATH"]}
    return subprocess.Popen(command, env=path | env, stderr=subprocess.PIPE, text=True)  # noqa: S603


def test_the_scan_worker_runs_until_it_is_stopped(aws: Aws, server: Server, clamd: Clamd) -> None:  # noqa: F811
    server.responses = [
        (200, {"stage": s, "changed": True, "evidenceId": None}) for s in ("received", "scanned")
    ]
    upload = uuid4()
    key = f"{uuid4()}/{upload}/{uuid4()}"
    aws.upload(key, b"a,b\n1,2\n", "text/csv")
    process = _start(_env(aws, server, clamd.scanner._address[1]), "--stage", "scan", "--emulator", aws.url)
    try:
        deadline = time.monotonic() + 40
        while not (sent := aws.messages("parse")) and time.monotonic() < deadline:
            time.sleep(0.2)
        assert process.poll() is None, process.stderr.read() if process.stderr else ""
        assert len(sent) == 1 and str(upload) in sent[0]["Body"]
        assert [str(r["path"]).rsplit("/", 1)[-1] for r in server.requests] == ["received", "scanned"]
        process.send_signal(signal.SIGTERM)
        _, log = process.communicate(timeout=40)
        assert process.returncode == 0, log
        assert "sourceIPAddress" not in log
    finally:
        process.kill()


def test_the_sweeper_makes_one_run(aws: Aws, server: Server) -> None:  # noqa: F811
    upload, tenant = uuid4(), uuid4()
    key = f"{tenant}/{upload}/{uuid4()}"
    aws.upload(key, b"x", "text/csv")
    aws.store("intermediate").put_new(f"{tenant}/{upload}/parsed-03", b"x", "application/json")
    server.responses = [
        (200, {"uploads": [{"uploadId": str(upload), "objectKey": key}]}),
        (200, {"changed": True}),
        (200, {"uploads": []}),
    ]
    names = [*_COMMON, "PSC_INTERMEDIATE_BUCKET"]
    env = {name: value for name, value in _env(aws, server).items() if name in names}
    process = _start(env, "--sweep", "--emulator", aws.url)
    _, log = process.communicate(timeout=60)
    assert process.returncode == 0, log
    assert aws.keys("quarantine") == aws.keys("intermediate") == []
    server.responses = [(503, {})]
    process = _start(env, "--sweep", "--emulator", aws.url)
    process.communicate(timeout=60)
    assert process.returncode == 1  # the job fails visibly
