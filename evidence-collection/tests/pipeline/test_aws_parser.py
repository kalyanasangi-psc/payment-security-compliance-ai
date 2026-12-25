"""The parser launcher (ADR-0010 amendment 12) against moto, with real processes as tasks. moto checks no
signature and runs no container: isolation, rights and signatures need the dev account."""

from __future__ import annotations

import dataclasses
import hashlib
import json
import logging
import re
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4

import pytest
from aws_emulator import ACCOUNT, REGION, Aws
from botocore.exceptions import ClientError, ReadTimeoutError
from conftest import World
from malicious_corpus import Item, corpus, eicar
from parser_tasks import HOSTILE, Ecs, launcher, make_ecs
from test_aws_sqs import _consumer, _drain, _hidden_and_waiting, _upload, cloud  # noqa: F401 - a fixture

from psc_evidence.pipeline import aws_parser
from psc_evidence.pipeline.aws_parser import (
    GRACE_SECONDS,
    LINK_SECONDS,
    MAX_OVERRIDES,
    OLD_SECONDS,
    FargateParser,
    ParserTasks,
)
from psc_evidence.pipeline.aws_s3 import S3ObjectStore, s3_client
from psc_evidence.pipeline.aws_sqs import PLATFORM
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import OcrConfig, Tesseract
from psc_evidence.pipeline.parser import ENVELOPE_END, envelope, run_sandboxed
from psc_evidence.pipeline.parser_task import rejection
from psc_evidence.pipeline.ports import (
    Parsed,
    ParseJob,
    ParserTaskFailedError,
    ParserUnavailableError,
    ParseStoppedError,
    Stage,
    StoreUnavailableError,
)
from psc_evidence.pipeline.stages import INTERMEDIATE_LEAVES, StageOutcome
from psc_evidence.pipeline.sweep import SweepResult, sweep

CSV = b"a,b\n1,2\n"


@dataclasses.dataclass
class Setup:
    ecs: Ecs
    tasks: ParserTasks

    def job(self, data: bytes = CSV, content_type: str = "text/csv", sha256: str | None = None) -> ParseJob:
        prefix = f"{uuid4()}/{uuid4()}/"
        self.ecs.aws.upload(prefix + "original", data, content_type)
        names = tuple(prefix + leaf for leaf in INTERMEDIATE_LEAVES)
        return ParseJob(prefix + "original", content_type, sha256 or hashlib.sha256(data).hexdigest(), names)

    def parse(self, job: ParseJob, **options: Any) -> Parsed:
        return launcher(self.ecs, self.tasks, **options).parse(job)

    def left(self) -> list[str]:
        return self.ecs.aws.keys("intermediate")


@pytest.fixture
def setup(aws: Aws, tmp_path: Path) -> Iterator[Setup]:
    ecs, tasks = make_ecs(aws, tmp_path / "work")
    yield Setup(ecs, tasks)
    ecs.end()


def test_a_file_is_parsed_in_a_task_of_its_own(setup: Setup) -> None:
    job = setup.job()
    parsed = setup.parse(job)
    stored = setup.ecs.aws.store("intermediate").get(job.output_keys[0], 10_000)
    assert parsed == Parsed(job.output_keys[0], hashlib.sha256(stored).hexdigest())
    [call] = setup.ecs.called("run_task")
    assert call["count"] == 1 and call["launchType"] == "FARGATE" and call["enableExecuteCommand"] is False
    assert call["cluster"] == setup.tasks.cluster and call["taskDefinition"] == setup.tasks.task_definition
    network = call["networkConfiguration"]["awsvpcConfiguration"]
    assert network["assignPublicIp"] == "DISABLED" and network["securityGroups"] == [
        setup.tasks.security_group
    ]
    # Nothing but the job is overridden: no role, no command, no image.
    assert set(call["overrides"]) == {"containerOverrides"}
    [container] = call["overrides"]["containerOverrides"]
    assert set(container) == {"name", "environment"} and len(container["environment"]) == 1
    assert setup.ecs.called("stop_task") == []


def test_every_start_has_its_own_token(setup: Setup) -> None:
    for _ in range(2):
        setup.parse(setup.job())
    first, second = setup.ecs.called("run_task")
    assert first["clientToken"] != second["clientToken"] and len(first["clientToken"]) == 32


def _parser_items() -> list[Item]:
    return [i for i in corpus() if i.stage == "parse" or i.status == "accepted"]


def test_the_malicious_corpus_ends_as_in_the_local_runner(aws: Aws, tmp_path: Path) -> None:
    """Gate #28's parser items through the task program: the same reason, or the very same output."""
    tesseract = Tesseract(OcrConfig())
    items = [i for i in _parser_items() if not i.requires_tesseract or tesseract.version() is not None]
    assert len(items) > 50
    ecs, tasks = make_ecs(aws, tmp_path / "shared" / "work")
    (tmp_path / "local").mkdir(mode=0o700)

    def check(item: Item) -> str | None:
        own = dataclasses.replace(ecs, root=tmp_path / item.name / "work", calls=[], processes={}, logs=[])
        own.root.mkdir(parents=True, mode=0o700)
        own.limits, own.command, own.ocr = item.limits, item.parser_command, item.ocr
        setup, data = Setup(own, tasks), item.build()
        job = setup.job(data, item.content_type)
        if item.swap_after_scan is not None:
            aws.upload(job.quarantine_key, item.swap_after_scan(), item.content_type)
        try:
            parsed = setup.parse(job)
        except ParseStoppedError as e:
            return None if (item.status, item.reason) == ("failed", e.reason) else f"{item.name}: {e.reason}"
        finally:
            own.end()
        if item.status != "accepted":
            return None if parsed.reason == item.reason else f"{item.name}: {parsed}"
        local = run_sandboxed(
            data,
            item.content_type,
            own.limits or ParserLimits(),
            work_root=tmp_path / "local",
            ocr=tesseract,
        )
        assert local.output is not None
        same = parsed.sha256 == hashlib.sha256(envelope(local.output, local.ocr_version)).hexdigest()
        return None if same else f"{item.name}: another output"

    with ThreadPoolExecutor(4) as pool:
        assert [problem for problem in pool.map(check, items) if problem] == []
    accepted = sum(item.status == "accepted" for item in items)
    assert len(aws.keys("intermediate")) == accepted  # no rejection is left behind


# ---------- Links ----------


_REGIONS = json.loads((Path(__file__).parents[3] / "infrastructure/policies/geographies.json").read_text())[
    "geographies"
]


@pytest.mark.parametrize("region", sorted(r for regions in _REGIONS.values() for r in regions))
def test_what_the_links_allow(aws: Aws, region: str) -> None:
    """In some regions botocore's own choice is an old signature, which leaves out If-None-Match."""
    client = s3_client(region)
    client._request_signer._credentials = _Credentials("T" * 1500)
    store = S3ObjectStore(client, aws.buckets["intermediate"], ACCOUNT)
    run = uuid4().hex
    for link, headers in (
        (store.sign_read("a/b/c", 900), "host;x-amz-expected-bucket-owner"),
        (
            store.sign_write("a/b/parsed-01", run, 900),
            "content-type;host;if-none-match;x-amz-expected-bucket-owner;x-amz-meta-run",
        ),
    ):
        parts = urlsplit(link)
        query = parse_qs(parts.query)
        assert parts.netloc == f"{aws.buckets['intermediate']}.s3.{region}.amazonaws.com"
        assert query["X-Amz-Algorithm"] == ["AWS4-HMAC-SHA256"]
        assert query["X-Amz-SignedHeaders"] == [headers] and query["X-Amz-Expires"] == ["900"]
        assert 1500 < len(link) < 2500


class _Credentials:
    """A role's session as on EKS, whose token takes most of a link's length."""

    def __init__(self, token: str) -> None:
        self.access_key, self.secret_key, self.token = "ASIAEXAMPLE", "x" * 40, token  # noqa: S105 - synthetic
        self.method, self.account_id = "container-role", None

    def get_frozen_credentials(self) -> _Credentials:
        return self

    def get_deferred_property(self, name: str) -> Any:
        return lambda: getattr(self, name, None)


@pytest.mark.parametrize(("token", "fits"), [(1500, True), (2500, True), (4000, False)])
def test_what_a_task_is_given_fits(
    setup: Setup, caplog: pytest.LogCaptureFixture, token: int, fits: bool
) -> None:
    client = s3_client(REGION, setup.ecs.aws.url)
    client._request_signer._credentials = _Credentials("T" * token)
    stores = {n: setup.ecs.aws.store(n, client) for n in ("quarantine", "intermediate")}
    if fits:
        assert setup.parse(setup.job(), **stores).reason is None
        [call] = setup.ecs.called("run_task")
        assert len(json.dumps(call["overrides"])) <= MAX_OVERRIDES
    else:
        with pytest.raises(ParserUnavailableError):
            setup.parse(setup.job(), **stores)
        assert setup.ecs.calls == [] and "ALERT parser: the links are too long" in caplog.text


@pytest.mark.parametrize("program", [None, HOSTILE + "sys.exit(1)", HOSTILE + "put(b'{}')"])
def test_no_link_is_logged(setup: Setup, caplog: pytest.LogCaptureFixture, program: str | None) -> None:
    caplog.set_level(logging.DEBUG, logger="psc_evidence")
    setup.ecs.program = program
    try:
        setup.parse(setup.job())
    except ParserTaskFailedError as e:
        assert "X-Amz" not in str(e)
    ours = "".join(record.getMessage() for record in caplog.records if record.name != "werkzeug")  # moto
    assert "parser: task ended" in ours and "X-Amz" not in ours + setup.ecs.output()


# ---------- What the uploader chose ----------


@pytest.mark.parametrize("content_type", ["application/x-unknown", "text/csv; " + "x" * 9000, "", "a\nb"])
def test_an_unknown_type_needs_no_task(setup: Setup, content_type: str) -> None:
    job = dataclasses.replace(setup.job(), content_type=content_type)
    assert setup.parse(job) == Parsed(reason="unsupported_type") and setup.ecs.calls == []


def test_a_changed_upload_is_not_parsed(setup: Setup) -> None:
    with pytest.raises(ParseStoppedError, match="object_changed"):
        setup.parse(setup.job(sha256="0" * 64))
    assert setup.left() == []


# ---------- Names ----------


def test_the_first_free_name_is_taken(setup: Setup) -> None:
    job, store = setup.job(), setup.ecs.aws.store("intermediate")
    for key in job.output_keys[:2]:
        store.put_new(key, b"x", "application/json")
    assert setup.parse(job).key == job.output_keys[2]
    for key in job.output_keys[3:]:
        store.put_new(key, b"x", "application/json")
    with pytest.raises(ParseStoppedError, match="output_names_taken"):
        setup.parse(job)
    assert len(setup.ecs.called("run_task")) == 1


def test_the_output_of_another_run_is_neither_taken_nor_deleted(setup: Setup) -> None:
    """Two workers have the same message and pick the same name. Both outputs are the same bytes."""
    job = setup.job()
    other = dataclasses.replace(setup.ecs, calls=[], processes={}, logs=[])
    first: list[Parsed] = []
    setup.ecs.before_start = lambda: (
        first.append(launcher(other, setup.tasks).parse(job)) if not first else None
    )
    with pytest.raises(ParserTaskFailedError, match="name taken"):
        setup.parse(job)
    assert setup.left() == [first[0].key] == [job.output_keys[0]]
    again = setup.parse(job)
    assert (again.key, again.sha256) == (job.output_keys[1], first[0].sha256)


# ---------- Hostile tasks ----------


@pytest.mark.parametrize(
    "act",
    [
        "pass",  # nothing written, exit code 0
        "put(b'')",
        "put(b'{}')",
        "put(b'[' * 400)",
        'put(b\'{"parserVersion":"psc-parser-1.2.0","rejected":"accepted"}\')',
        'put(b\'{"parserVersion":"psc-parser-1.2.0","rejected":["malformed_csv"]}\')',
        'put(b\'{"parserVersion":"psc-parser-0.0.1","rejected":"malformed_csv"}\')',
        'put(b\'{"document":{},"parserVersion":"psc-parser-0.0.1"}\')',
        'put(b\'{"document":\' + b"1" * 5000000 + b"}")',
        'put(b"x" * 5000000 + b\',"parserVersion":"psc-parser-1.2.0"}\')',
        "os.abort()",
        "sys.exit(0)",
    ],
)
def test_a_task_that_writes_nothing_usable_decides_nothing(setup: Setup, act: str) -> None:
    setup.ecs.program = HOSTILE + act
    with pytest.raises(ParserTaskFailedError):
        setup.parse(setup.job())
    assert setup.left() == []


def test_a_task_with_too_much_output(setup: Setup) -> None:
    setup.ecs.program = (
        HOSTILE + 'put(b\'{"document":\' + b"1" * 3000000 + b\',"parserVersion":"psc-parser-1.2.0"}\')'
    )
    limits = dataclasses.replace(ParserLimits(), output_bytes=1_000_000)
    with pytest.raises(ParserTaskFailedError, match="too large"):
        setup.parse(setup.job(), limits=limits)
    assert setup.left() == []
    assert setup.parse(setup.job()).reason is None  # within the usual limit the DLP stage judges it


def test_the_exit_code_decides_nothing(setup: Setup) -> None:
    output = json.dumps(rejection("malformed_csv").decode())
    setup.ecs.program = HOSTILE + f"put({output}.encode()); sys.exit(137)"
    assert setup.parse(setup.job()).reason == "malformed_csv"
    assert setup.left() == []


def test_an_output_under_another_name_or_run_is_not_found(setup: Setup) -> None:
    good = f"put(b'{{\"document\":{{}}' + {ENVELOPE_END!r}, "
    setup.ecs.program = HOSTILE + good + 'url=job["write"].replace("parsed-01", "parsed-02"))'
    with pytest.raises(ParserTaskFailedError, match="no output"):
        setup.parse(setup.job())  # S3 would refuse it: the name is signed. moto checks no signature.
    setup.ecs.program = HOSTILE + good + '**{"x-amz-meta-run": "0" * 32})'
    with pytest.raises(ParserTaskFailedError, match="name taken"):
        setup.parse(setup.job())


# ---------- When ECS or the task fails ----------


def _error(code: str, status: int = 400) -> ClientError:
    answer = {
        "Error": {"Code": code, "Message": "X-Amz-secret"},
        "ResponseMetadata": {"HTTPStatusCode": status},
    }
    return ClientError(answer, "RunTask")


@pytest.mark.parametrize(
    "answer",
    [
        _error("ThrottlingException"),
        _error("AccessDeniedException"),
        _error("ClusterNotFoundException"),
        ReadTimeoutError(endpoint_url="X-Amz-secret"),
        {"tasks": [], "failures": [{"reason": "Capacity is unavailable at this time"}]},
        {"tasks": [], "failures": [{"reason": "X-Amz-secret&"}]},
        {},
    ],
)
def test_no_task_could_be_started(
    setup: Setup, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, answer: Any
) -> None:
    def run_task(**_: Any) -> Any:
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(setup.ecs, "run_task", run_task)
    with pytest.raises(ParserUnavailableError):
        setup.parse(setup.job())
    assert "no task started" in caplog.text and "X-Amz-secret" not in caplog.text


def test_a_start_without_an_answer_starts_one_task_only(setup: Setup) -> None:
    """botocore repeats the call itself; ECS knows the second one by its token."""
    client, seen = setup.ecs.client, list[Any]()

    def lose_first(request: Any, **_: object) -> None:
        seen.append(json.loads(request.body)["clientToken"])
        if len(seen) == 1:
            raise ReadTimeoutError(endpoint_url="lost")

    client.meta.events.register("before-send.ecs.RunTask", lose_first)
    setup.parse(setup.job())
    assert len(seen) == 2 and seen[0] == seen[1]


@pytest.mark.parametrize("code", ["TaskFailedToStart", "SpotInterruption", "InfrastructureHealth"])
def test_a_task_that_ended_for_the_platforms_reasons(setup: Setup, code: str) -> None:
    setup.ecs.program, setup.ecs.stop_code = "raise SystemExit(1)", code
    with pytest.raises(ParserUnavailableError):
        setup.parse(setup.job())


def test_an_image_that_cannot_be_pulled(setup: Setup) -> None:
    """The container has ended, but the task has no stop code yet."""
    setup.ecs.program, setup.ecs.image_missing = "raise SystemExit(1)", True
    with pytest.raises(ParserUnavailableError):
        setup.parse(setup.job())


@pytest.mark.parametrize("code", [2, 3])
def test_tasks_that_cannot_work_are_the_platforms_fault_after_three_tenants(setup: Setup, code: int) -> None:
    parser = launcher(setup.ecs, setup.tasks)

    def fails(job: ParseJob, program: str | None, error: type[Exception] | None) -> None:
        setup.ecs.program = program
        if error is None:
            assert parser.parse(job).reason is None
        else:
            with pytest.raises(error):
                parser.parse(job)

    ends = f"raise SystemExit({code})"
    same = setup.job()
    for _ in range(4):  # one tenant alone may be hostile
        fails(same, ends, ParserTaskFailedError)
    fails(setup.job(), ends, ParserTaskFailedError)
    fails(setup.job(), ends, ParserUnavailableError)
    fails(setup.job(), ends, ParserUnavailableError)
    fails(setup.job(), None, None)  # works again
    fails(setup.job(), ends, ParserTaskFailedError)


def test_a_slow_end_with_such_a_code_is_no_hint(setup: Setup) -> None:
    """Else tasks that hold the worker until their links end would be tried again and again."""
    clock = _Clock()
    parser = launcher(setup.ecs, setup.tasks, clock=clock)
    setup.ecs.program = "raise SystemExit(3)"
    setup.ecs.before_start = lambda: clock.sleep(181)
    for _ in range(4):
        with pytest.raises(ParserTaskFailedError):
            parser.parse(setup.job())


@pytest.mark.parametrize("lost_by", ["timeout", "server"])
def test_a_started_task_without_any_answer_is_stopped(
    setup: Setup, monkeypatch: pytest.MonkeyPatch, lost_by: str
) -> None:
    real = setup.ecs.run_task

    def lost(**call: Any) -> Any:
        real(**call)
        raise (
            ReadTimeoutError(endpoint_url="lost") if lost_by == "timeout" else _error("ServerException", 500)
        )

    setup.ecs.program = "import time; time.sleep(600)"
    monkeypatch.setattr(setup.ecs, "run_task", lost)
    with pytest.raises(ParserUnavailableError):
        setup.parse(setup.job())
    [process] = setup.ecs.processes.values()
    assert process.poll() is not None


class _Clock:
    """Time that passes only while the launcher waits."""

    def __init__(self) -> None:
        self.now = 1_000_000_000.0

    def __call__(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.now += seconds


def test_a_task_that_never_ends_is_stopped(setup: Setup, caplog: pytest.LogCaptureFixture) -> None:
    setup.ecs.program, clock = "import time; time.sleep(600)", _Clock()
    begun = clock.now
    with pytest.raises(ParserTaskFailedError):
        setup.parse(setup.job(), clock=clock, sleep=clock.sleep)
    assert LINK_SECONDS <= clock.now - begun <= LINK_SECONDS + 60
    [stopped] = setup.ecs.called("stop_task")
    assert stopped["cluster"] == setup.tasks.cluster and "did not end in time" in caplog.text
    assert len(setup.ecs.called("describe_tasks")) < 120


class _Cluster:
    """ECS with tasks of given ages, a few to a page."""

    def __init__(self, ages: dict[str, float], now: float, page: int = 2) -> None:
        self.created = {arn: datetime.fromtimestamp(now - age, UTC) for arn, age in ages.items()}
        self.page = page
        self.calls: list[str] = []
        self.stopped: list[str] = []
        self.clusters: set[str] = set()

    def list_tasks(self, cluster: str, desiredStatus: str, nextToken: str = "0") -> Any:  # noqa: N803 - AWS's names
        assert desiredStatus == "RUNNING"
        self.calls.append("ListTasks")
        self.clusters.add(cluster)
        start, arns = int(nextToken), list(self.created)
        end = start + self.page
        return {"taskArns": arns[start:end]} | ({"nextToken": str(end)} if end < len(arns) else {})

    def describe_tasks(self, cluster: str, tasks: list[str]) -> Any:
        assert 0 < len(tasks) <= 100
        self.calls.append("DescribeTasks")
        self.clusters.add(cluster)
        return {"tasks": [{"taskArn": arn, "createdAt": self.created[arn]} for arn in tasks]}

    def stop_task(self, cluster: str, task: str, reason: str) -> None:
        self.clusters.add(cluster)
        self.stopped.append(task)
        if task == "stubborn":
            raise _error("ServerException", 500)


def _watcher(setup: Setup, client: Any, clock: _Clock) -> FargateParser:
    store = setup.ecs.aws.store("quarantine")
    return FargateParser(client, setup.tasks, store, store, clock=clock)


def test_old_tasks_are_stopped_and_young_ones_not(setup: Setup, caplog: pytest.LogCaptureFixture) -> None:
    clock = _Clock()
    ages = {
        "new": 0,
        "stubborn": 5000,
        "at its end": LINK_SECONDS + 60,
        "old": OLD_SECONDS + 1,
        "older": 9999,
    }
    cluster = _Cluster(ages, clock.now)
    _watcher(setup, cluster, clock).stop_old_tasks()
    assert cluster.stopped == ["stubborn", "old", "older"]
    assert cluster.clusters == {setup.tasks.cluster}
    assert caplog.text.count("ALERT parser: an old task") == 3


def test_a_look_for_old_tasks_ends_when_ecs_is_slow(setup: Setup) -> None:
    clock = _Clock()

    class Slow(_Cluster):
        def stop_task(self, cluster: str, task: str, reason: str) -> None:
            super().stop_task(cluster, task, reason)
            clock.now += 20

    cluster = Slow({f"task {n}": 9999 for n in range(9)}, clock.now, page=9)
    _watcher(setup, cluster, clock).stop_old_tasks()
    assert cluster.stopped == ["task 0", "task 1"]


def test_a_waiting_launcher_never_takes_its_own_task_for_an_old_one() -> None:
    assert OLD_SECONDS > LINK_SECONDS + GRACE_SECONDS + 10 + 300  # and five minutes between the clocks


def test_old_tasks_are_looked_for_once_a_minute(setup: Setup) -> None:
    clock = _Clock()
    cluster = _Cluster({}, clock.now)
    watcher = _watcher(setup, cluster, clock)
    for _ in range(12):
        watcher.stop_old_tasks()
        clock.now += 10
    assert cluster.calls == ["ListTasks"] * 2


def test_a_launcher_that_waits_for_its_task_looks_too(setup: Setup) -> None:
    setup.parse(setup.job())
    assert setup.ecs.called("list_tasks") == [{"cluster": setup.tasks.cluster, "desiredStatus": "RUNNING"}]
    assert setup.ecs.called("stop_task") == []


@pytest.mark.parametrize("broken", ["list_tasks", "describe_tasks"])
def test_without_an_answer_the_work_goes_on(
    setup: Setup, caplog: pytest.LogCaptureFixture, monkeypatch: pytest.MonkeyPatch, broken: str
) -> None:
    clock = _Clock()
    cluster = _Cluster({"old": 9999}, clock.now)

    def refuse(**_: Any) -> Any:
        raise _error("AccessDeniedException")

    monkeypatch.setattr(cluster, broken, refuse)
    _watcher(setup, cluster, clock).stop_old_tasks()
    assert cluster.stopped == [] and "not looked for (AccessDeniedException)" in caplog.text


def test_the_next_look_goes_on_where_a_slow_one_stopped(setup: Setup) -> None:
    clock = _Clock()

    class Slow(_Cluster):
        def describe_tasks(self, cluster: str, tasks: list[str]) -> Any:
            clock.now += 31
            return super().describe_tasks(cluster, tasks)

    cluster = Slow({"a": 9999, "b": 0, "c": 0, "d": 9999}, clock.now)
    watcher = _watcher(setup, cluster, clock)
    watcher.stop_old_tasks()
    assert cluster.stopped == ["a"]
    clock.now += 60
    watcher.stop_old_tasks()
    assert cluster.stopped == ["a", "d"]


def test_ten_failed_looks_raise_an_alert(setup: Setup, caplog: pytest.LogCaptureFixture) -> None:
    clock = _Clock()
    watcher = _watcher(setup, object(), clock)
    for _ in range(10):
        assert "ALERT" not in caplog.text
        watcher.stop_old_tasks()
        clock.now += 60
    assert "ALERT parser: old tasks cannot be looked for" in caplog.text


def test_the_launchers_policy_allows_exactly_its_calls() -> None:
    """The ECS calls in the code and the reviewed policy in infrastructure/policies/iam."""
    repository = Path(__file__).resolve().parents[3]
    policy = json.loads((repository / "infrastructure/policies/iam/parser-launcher.json").read_text())
    actions = [s["Action"] for s in policy["Statement"]]
    allowed = {a for entry in actions for a in ([entry] if isinstance(entry, str) else entry)}
    code = Path(aws_parser.__file__).read_text()
    called = {
        "ecs:" + "".join(w.title() for w in m.split("_")) for m in re.findall(r"_client\.(\w+)\(", code)
    }
    # Starting a task with tags and an execution role needs these two as well.
    assert allowed == called | {"ecs:TagResource", "iam:PassRole"}


def test_a_task_that_never_starts_says_nothing_about_the_file(
    setup: Setup, monkeypatch: pytest.MonkeyPatch
) -> None:
    setup.ecs.program, clock = "import time; time.sleep(600)", _Clock()
    waiting = {
        "tasks": [{"lastStatus": "PENDING", "containers": [{"name": "parser", "lastStatus": "PENDING"}]}]
    }
    monkeypatch.setattr(setup.ecs, "describe_tasks", lambda **_: waiting)
    with pytest.raises(ParserUnavailableError):
        setup.parse(setup.job(), clock=clock, sleep=clock.sleep)
    assert len(setup.ecs.called("stop_task")) == 1


def test_a_task_whose_state_is_unknown_for_a_while(setup: Setup, monkeypatch: pytest.MonkeyPatch) -> None:
    answers: list[Any] = [_error("ThrottlingException"), {"tasks": [], "failures": [{"reason": "MISSING"}]}]
    real = setup.ecs.describe_tasks

    def describe(**call: Any) -> Any:
        answer = answers.pop(0) if answers else real(**call)
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(setup.ecs, "describe_tasks", describe)
    assert setup.parse(setup.job()).reason is None


def test_a_task_that_ecs_forgot(setup: Setup, monkeypatch: pytest.MonkeyPatch) -> None:
    clock = _Clock()
    setup.ecs.program = "import time; time.sleep(600)"
    monkeypatch.setattr(setup.ecs, "describe_tasks", lambda **_: {"tasks": []})
    with pytest.raises(ParserUnavailableError):
        setup.parse(setup.job(), clock=clock, sleep=clock.sleep)
    assert len(setup.ecs.called("stop_task")) == 1


def test_a_worker_that_is_interrupted_stops_its_task(setup: Setup) -> None:
    setup.ecs.program = "import time; time.sleep(600)"

    def interrupted(_seconds: float) -> None:
        raise KeyboardInterrupt

    with pytest.raises(KeyboardInterrupt):
        setup.parse(setup.job(), sleep=interrupted)
    [process] = setup.ecs.processes.values()
    assert process.poll() is not None


def test_an_output_that_cannot_be_read_or_deleted(setup: Setup, monkeypatch: pytest.MonkeyPatch) -> None:
    store = setup.ecs.aws.store("intermediate")

    def broken(_key: str) -> Any:
        raise StoreUnavailableError("s3")

    monkeypatch.setattr(store, "delete", broken)
    setup.ecs.program = HOSTILE + "put(b'{}')"
    with pytest.raises(ParserTaskFailedError):
        setup.parse(setup.job(), intermediate=store)
    setup.ecs.program, real, tries = None, store.open_run, list[str]()

    def shaky(key: str) -> Any:
        tries.append(key)
        return broken(key) if len(tries) < 3 else real(key)

    monkeypatch.setattr(store, "open_run", shaky)
    assert setup.parse(setup.job(), intermediate=store).reason is None and len(tries) == 3
    monkeypatch.setattr(store, "open_run", broken)
    with pytest.raises(StoreUnavailableError):
        setup.parse(setup.job(), intermediate=store)


# ---------- The parse stage and the whole pipeline ----------


@pytest.fixture
def fargate(cloud: World, aws: Aws, tmp_path: Path) -> Iterator[Ecs]:  # noqa: F811
    ecs, tasks = make_ecs(aws, tmp_path / "tasks" / "work")
    cloud.pipeline.parser = launcher(ecs, tasks)
    cloud.pipeline.config = dataclasses.replace(cloud.pipeline.config, redelivers=True)
    yield ecs
    ecs.end()


def test_the_whole_pipeline_with_tasks(
    cloud: World,  # noqa: F811
    aws: Aws,
    fargate: Ecs,
    caplog: pytest.LogCaptureFixture,
) -> None:
    good = _upload(aws, cloud, b"name,card\nAnna,4111111111111111\n")
    malware = _upload(aws, cloud, eicar(), "text/plain")
    broken = _upload(aws, cloud, b'{"a": ', "application/json")
    prohibited = _upload(aws, cloud, b"note\nPIN: 4821\n", "text/plain")
    _drain(aws, cloud)
    uploads = cloud.core.uploads
    assert [uploads[u].stage for u in (good, malware, broken, prohibited)] == ["accepted"] + ["rejected"] * 3
    assert uploads[broken].rejection_reason == "malformed_json"
    assert len(fargate.called("run_task")) == 3  # not for the malware
    [key] = aws.keys("evidence")
    assert b"4111111111111111" not in aws.store("evidence").get(key, 10_000)
    assert aws.keys("quarantine") == aws.keys("intermediate") == []
    assert [_hidden_and_waiting(aws, q) for q in aws.queues] == [(0, 0)] * 6
    assert "ALERT" not in caplog.text


def test_a_changed_upload_fails_and_leaves_nothing(cloud: World, aws: Aws, fargate: Ecs) -> None:  # noqa: F811
    upload = _upload(aws, cloud, CSV)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    aws.upload(cloud.core.uploads[upload].object_key, b"a,b\n3,4\n", "text/csv")
    aws.messages("scan")
    assert _consumer(aws, Stage.PARSE, cloud.pipeline).poll()
    assert cloud.core.uploads[upload].failure_reason == "object_changed"
    assert aws.keys("quarantine") == aws.keys("intermediate") == []


def test_a_failing_task_is_tried_again_and_then_fails_the_upload(
    cloud: World,  # noqa: F811
    aws: Aws,
    fargate: Ecs,
) -> None:
    fargate.program = HOSTILE + "sys.exit(0)"
    upload = _upload(aws, cloud, CSV)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    consumer, outcomes = _consumer(aws, Stage.PARSE, cloud.pipeline), list[StageOutcome]()
    consumer.outcomes = outcomes.append
    assert consumer.poll() and consumer.trouble == str(cloud.tenant)  # it may be the file
    assert [(o.status, o.reason) for o in outcomes] == [("failed", "parser_task_failed")]
    assert len(fargate.called("run_task")) == 2  # a hostile file must not hold the worker for long
    assert cloud.core.uploads[upload].stage == "failed" and cloud.core.accepted_uploads() == []


@pytest.mark.parametrize(("data", "stage"), [(CSV, "parsed"), (b'"', "rejected")], ids=["parsed", "rejected"])
def test_a_report_without_an_answer_needs_no_second_task(
    cloud: World,  # noqa: F811
    aws: Aws,
    fargate: Ecs,
    data: bytes,
    stage: str,
) -> None:
    upload = _upload(aws, cloud, data)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    cloud.core.unavailable_calls = 2
    assert _consumer(aws, Stage.PARSE, cloud.pipeline).poll()
    assert cloud.core.uploads[upload].stage == stage and len(fargate.called("run_task")) == 1
    assert len(aws.keys("intermediate")) == (stage == "parsed")


def test_while_core_is_away_the_output_is_not_left(cloud: World, aws: Aws, fargate: Ecs) -> None:  # noqa: F811
    upload = _upload(aws, cloud, CSV)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    cloud.core.unavailable_calls = 1000
    assert _consumer(aws, Stage.PARSE, cloud.pipeline).poll()
    assert cloud.core.uploads[upload].stage == "scanned" and len(fargate.called("run_task")) == 1
    assert aws.keys("intermediate") == [] and len(aws.keys("quarantine")) == 1


def test_an_unknown_type_after_a_change_is_not_a_rejection(cloud: World, aws: Aws, fargate: Ecs) -> None:  # noqa: F811
    upload = _upload(aws, cloud, CSV)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    aws.upload(cloud.core.uploads[upload].object_key, b"other", "application/x-unknown")
    aws.messages("scan")
    assert _consumer(aws, Stage.PARSE, cloud.pipeline).poll()
    assert cloud.core.uploads[upload].failure_reason == "object_changed"
    assert fargate.called("run_task") == []


def test_without_capacity_the_message_waits(
    cloud: World,  # noqa: F811
    aws: Aws,
    fargate: Ecs,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    upload = _upload(aws, cloud, CSV)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    monkeypatch.setattr(fargate, "run_task", lambda **_: {"tasks": [], "failures": [{"reason": "Capacity"}]})
    consumer = _consumer(aws, Stage.PARSE, cloud.pipeline)
    assert consumer.poll() and consumer.trouble == PLATFORM
    assert cloud.core.uploads[upload].stage == "scanned" and len(aws.keys("quarantine")) == 1
    assert _hidden_and_waiting(aws, "parse") == (1, 0) and aws.messages("parse-dead") == []


def test_a_launcher_that_dies_leaves_no_harm(
    cloud: World,  # noqa: F811
    aws: Aws,
    fargate: Ecs,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Its task writes after the next run has begun, under the same name. That run finds the other's
    output, takes the next name, and the sweep removes the rest."""
    upload = _upload(aws, cloud, CSV)
    assert _consumer(aws, Stage.SCAN, cloud.pipeline).poll()
    parser = cloud.pipeline.parser
    assert isinstance(parser, FargateParser)
    record = cloud.core.uploads[upload]
    prefix = record.object_key.rsplit("/", 1)[0] + "/"
    job = ParseJob(record.object_key, "text/csv", hashlib.sha256(CSV).hexdigest(), (prefix + "parsed-01",))
    late = f"import time; time.sleep(1); put(b'{{\"document\":{{}}' + {ENVELOPE_END!r})"
    fargate.program = HOSTILE + late

    class DiedError(BaseException):
        pass

    def die(*_: object) -> None:
        raise DiedError

    with monkeypatch.context() as m:
        m.setattr(parser, "_wait", die)
        m.setattr(parser, "_stop", lambda _task: None)
        with pytest.raises(DiedError):
            parser.parse(job)
    [orphan] = fargate.processes.values()

    def slower() -> None:  # the second run has picked its name; now the first one's task writes
        orphan.wait()
        fargate.program = None

    fargate.before_start = slower
    _drain(aws, cloud)
    assert record.stage == "accepted" and len(fargate.called("run_task")) == 3
    assert aws.keys("intermediate") == [prefix + "parsed-01"]
    cloud.core.hours = 25
    assert sweep(aws.store("quarantine"), aws.store("intermediate"), cloud.core) == SweepResult(1, 0)
    assert aws.keys("intermediate") == []
