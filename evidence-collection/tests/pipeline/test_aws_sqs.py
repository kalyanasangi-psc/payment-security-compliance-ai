"""The SQS adapter and its consumer (ADR-0010 amendments 8 and 11), and the whole pipeline on the emulator.
Synthetic data only."""

from __future__ import annotations

import dataclasses
import json
import logging
import time
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from aws_emulator import Aws
from conftest import World, make_world
from malicious_corpus import eicar

from psc_evidence.pipeline import stages
from psc_evidence.pipeline.aws_sqs import PLATFORM, Consumer, Lease, UnreadableMessageError, read_message
from psc_evidence.pipeline.ports import (
    IntakeRefusedError,
    Message,
    QueueUnavailableError,
    Stage,
    StageIntakes,
)
from psc_evidence.pipeline.stages import Pipeline, StageOutcome
from psc_evidence.pipeline.sweep import SweepResult, sweep

DATA = b"name,card\nAnna,4111111111111111\n"
SHA = "a" * 64
TENANT, UPLOAD, LEAF = "6f1c3b1e-8f3a-4b57-9a53-0d9f5a1f2c11", "0b0a1f5e-7f0e-4c5e-8a77-2f3f1f9a9b10", uuid4()
KEY = f"{TENANT}/{UPLOAD}/{LEAF}"
OUTPUT = f"{TENANT}/{UPLOAD}/parsed-01"
PARSE = {"uploadId": UPLOAD, "quarantineKey": KEY, "sha256": SHA}
DLP = PARSE | {"intermediateKey": OUTPUT, "intermediateSha256": "b" * 64}
ADDRESS = "203.0.113.77"


def _event(
    key: str = KEY, bucket: str = "q", name: str = "ObjectCreated:Post", source: str = "aws:s3"
) -> Any:
    return {
        "eventSource": source,
        "eventName": name,
        "requestParameters": {"sourceIPAddress": ADDRESS},
        "s3": {"bucket": {"name": bucket}, "object": {"key": key}},
    }


# ---------- Messages ----------


def test_what_is_sent_is_what_the_lld_says(aws: Aws) -> None:
    message = Message(UUID(UPLOAD), KEY, OUTPUT, SHA, "b" * 64)
    aws.queue().send(Stage.PARSE, message)
    aws.queue().send(Stage.DLP, message)
    for stage, expected in ((Stage.PARSE, PARSE), (Stage.DLP, DLP)):
        [sent] = aws.messages(stage.value)
        assert json.loads(sent["Body"]) == expected
        assert sent["Attributes"]["MessageGroupId"] == TENANT
        [read] = read_message(stage, sent["Body"], "q")
        assert (read.upload_id, read.quarantine_key, read.sha256) == (UUID(UPLOAD), KEY, SHA)
        assert (read.intermediate_key is not None) == (stage is Stage.DLP)
    for stage, bad in ((Stage.SCAN, message), (Stage.PARSE, Message(UUID(UPLOAD), KEY)),
                       (Stage.PARSE, Message(uuid4(), KEY, None, SHA))):  # fmt: skip
        with pytest.raises(ValueError):
            aws.queue().send(stage, bad)


def test_s3_events() -> None:
    def read(event: Any) -> list[Message]:
        return read_message(Stage.SCAN, json.dumps(event), "q")

    assert read({"Service": "Amazon S3", "Event": "s3:TestEvent", "Bucket": "q"}) == []
    assert read({"Records": [_event()]}) == [Message(UUID(UPLOAD), KEY)]
    assert read({"Records": [_event(KEY.replace("-", "%2D")), _event()]}) == [Message(UUID(UPLOAD), KEY)] * 2
    for event, reason in (
        ({"Records": [_event(bucket="other")]}, "foreign_bucket"),
        ({"Records": [_event(), _event(bucket="other")]}, "foreign_bucket"),
        ({"Records": [_event(name="ObjectRemoved:Delete")]}, "invalid_event"),
        ({"Records": [_event(source="aws:sns")]}, "invalid_event"),
        ({"Records": []}, "invalid_event"),
        ({"Records": [1]}, "invalid_event"),
        ({"Records": [{}]}, "invalid_event"),
        ({}, "invalid_event"),
        ({"Records": [_event(key=f"{TENANT}/{UPLOAD}")]}, "invalid_key"),
        ({"Records": [_event(key=f"{TENANT}/x/{LEAF}")]}, "invalid_key"),
        ({"Records": [_event(key=f"x/{UPLOAD}/{LEAF}")]}, "invalid_key"),
        ({"Records": [_event(key="..%2F" + KEY)]}, "invalid_key"),
        ({"Records": [_event(key="%FF")]}, "invalid_key"),
    ):
        with pytest.raises(UnreadableMessageError) as e:
            read(event)
        assert e.value.reason == reason, event


@pytest.mark.parametrize(
    "body",
    ["", "[]", "1", '{"a":1,"a":2}', "[" * 100_000]
    + [
        json.dumps(value)
        for value in (
            {k: v for k, v in DLP.items() if k != "sha256"},
            DLP | {"tenant": TENANT},
            DLP | {"sha256": None},
            DLP | {"sha256": "A" * 64},
            DLP | {"sha256": SHA + "\n"},
            DLP | {"uploadId": "x"},
            DLP | {"uploadId": str(uuid4())},
            DLP | {"intermediateKey": f"{TENANT}/{uuid4()}/parsed-01"},
            DLP | {"intermediateKey": f"{TENANT}/{UPLOAD}/parsed-17"},
            DLP | {"quarantineKey": "x" * 2000},
        )
    ],
)
def test_malformed_stage_messages(body: str) -> None:
    with pytest.raises(UnreadableMessageError):
        read_message(Stage.DLP, body, "q")


# ---------- The consumer ----------


class _NoScanner:
    """Stage behaviour is replaced in these tests."""


def _consumer(
    aws: Aws, stage: Stage, pipeline: Any = None, lease: Lease | None = None, timer: Any = None
) -> Consumer:
    queue = aws.queue()
    p = pipeline or Pipeline(*[aws.store("quarantine")] * 3, queue, _NoScanner(), None)  # type: ignore[arg-type]
    url = aws.queues[stage.value]
    return Consumer(
        aws.sqs, timer or aws.sqs, p, queue, stage, url, aws.buckets["quarantine"], lease, wait_seconds=0
    )


def _hidden_and_waiting(aws: Aws, queue: str) -> tuple[int, int]:
    names = ["ApproximateNumberOfMessagesNotVisible", "ApproximateNumberOfMessages"]
    found = aws.sqs.get_queue_attributes(QueueUrl=aws.queues[queue], AttributeNames=names)["Attributes"]
    return int(found[names[0]]), int(found[names[1]])


def _stage(monkeypatch: pytest.MonkeyPatch, stage: Stage, body: Any) -> None:
    monkeypatch.setitem(stages.STAGES, stage, body)


def test_deleted_only_after_the_stage_returned(aws: Aws, monkeypatch: pytest.MonkeyPatch) -> None:
    during: list[tuple[int, int]] = []

    def body(_p: Pipeline, m: Message) -> StageOutcome:
        during.append(_hidden_and_waiting(aws, "parse"))
        return StageOutcome(Stage.PARSE, m.upload_id, "forwarded")

    _stage(monkeypatch, Stage.PARSE, body)
    aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))
    consumer = _consumer(aws, Stage.PARSE)
    assert consumer.poll() is True
    assert during == [(1, 0)] and _hidden_and_waiting(aws, "parse") == (0, 0)
    assert consumer.poll() is False


@pytest.mark.parametrize("error", [RuntimeError("secret-content"), QueueUnavailableError("sqs")])
def test_a_crashing_stage_gets_the_message_three_times(
    aws: Aws, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, error: Exception
) -> None:
    calls: list[UUID] = []

    def body(_p: Pipeline, m: Message) -> StageOutcome:
        calls.append(m.upload_id)
        raise error

    _stage(monkeypatch, Stage.PARSE, body)
    aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))
    consumer = _consumer(aws, Stage.PARSE, lease=Lease(1, 60))
    for _ in range(3):
        assert consumer.poll() is True
        time.sleep(1.1)
    assert consumer.poll() is False
    assert calls == [UUID(UPLOAD)] * 3 and "secret-content" not in caplog.text
    [dead] = aws.messages("parse-dead")
    assert json.loads(dead["Body"]) == PARSE


def test_a_long_stage_keeps_its_message(aws: Aws, monkeypatch: pytest.MonkeyPatch) -> None:
    seen: list[int] = []

    def body(_p: Pipeline, m: Message) -> StageOutcome:
        for _ in range(5):
            time.sleep(0.5)
            seen.append(_hidden_and_waiting(aws, "parse")[1])
        return StageOutcome(Stage.PARSE, m.upload_id, "forwarded")

    _stage(monkeypatch, Stage.PARSE, body)
    aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))
    assert _consumer(aws, Stage.PARSE, lease=Lease(1, 60)).poll()
    assert seen == [0] * 5 and _hidden_and_waiting(aws, "parse") == (0, 0)


class _Timer:
    """Fails as told, then works."""

    def __init__(self, inner: Any, errors: list[Exception]) -> None:
        self.inner, self.errors, self.calls = inner, errors, 0

    def change_message_visibility(self, **options: Any) -> None:
        self.calls += 1
        if self.errors:
            raise self.errors.pop(0)
        self.inner.change_message_visibility(**options)


def _slow_stage(aws: Aws, monkeypatch: pytest.MonkeyPatch, timer: _Timer, seconds: float) -> list[int]:
    visible: list[int] = []

    def body(_p: Pipeline, m: Message) -> StageOutcome:
        time.sleep(seconds)
        visible.append(_hidden_and_waiting(aws, "parse")[1])
        return StageOutcome(Stage.PARSE, m.upload_id, "forwarded")

    _stage(monkeypatch, Stage.PARSE, body)
    aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))
    assert _consumer(aws, Stage.PARSE, lease=Lease(2, 60), timer=timer).poll()
    return visible


def test_the_timer_survives_any_error_and_tries_again_soon(
    aws: Aws, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    timer = _Timer(aws.sqs, [RuntimeError("secret-text"), Exception("unparsable")])
    assert _slow_stage(aws, monkeypatch, timer, 3.0) == [0]
    assert timer.calls >= 4 and "ALERT" not in caplog.text and "secret-text" not in caplog.text


def test_a_message_that_could_not_be_kept_hidden_raises_one_alert(
    aws: Aws, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    timer = _Timer(aws.sqs, [OSError()] * 1000)
    assert _slow_stage(aws, monkeypatch, timer, 3.0) == [1]
    assert caplog.text.count("another worker may have this message") == 1


def test_a_message_is_not_held_for_ever(
    aws: Aws, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    visible: list[int] = []

    def body(_p: Pipeline, m: Message) -> StageOutcome:
        time.sleep(1.8)
        visible.append(_hidden_and_waiting(aws, "parse")[1])
        return StageOutcome(Stage.PARSE, m.upload_id, "forwarded")

    _stage(monkeypatch, Stage.PARSE, body)
    aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))
    _consumer(aws, Stage.PARSE, lease=Lease(1, 0)).poll()
    assert visible == [1] and "ALERT stage parse: a message takes too long" in caplog.text


def test_an_unreadable_message_leaves_only_its_reason(aws: Aws, caplog: pytest.LogCaptureFixture) -> None:
    body = json.dumps({"Records": [_event(bucket="foreign")]})
    aws.sqs.send_message(QueueUrl=aws.queues["scan"], MessageBody=body)
    with caplog.at_level(logging.DEBUG, logger="psc_evidence"):
        assert _consumer(aws, Stage.SCAN).poll()
    assert _hidden_and_waiting(aws, "scan") == (0, 0)
    [dead] = aws.messages("scan-dead")
    assert json.loads(dead["Body"]) == {"reason": "foreign_bucket"}
    assert "ALERT stage scan: unreadable message: foreign_bucket" in caplog.text
    assert ADDRESS not in caplog.text and KEY not in caplog.text


def test_an_unreadable_message_stays_if_the_dead_letter_queue_is_down(aws: Aws) -> None:
    aws.sqs.send_message(QueueUrl=aws.queues["scan"], MessageBody="{}")
    aws.queues["scan-dead"] += "-none"
    assert _consumer(aws, Stage.SCAN).poll()
    assert _hidden_and_waiting(aws, "scan") == (1, 0)


def test_the_queue_is_down(aws: Aws) -> None:
    aws.queues["parse"] += "-none"
    with pytest.raises(QueueUnavailableError):
        _consumer(aws, Stage.PARSE).poll()
    with pytest.raises(QueueUnavailableError):
        aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))


# ---------- The whole pipeline ----------


@pytest.fixture
def cloud(world: World, aws: Aws) -> World:
    """The world's stages on S3 and SQS, the parser as a child process (with tasks: test_aws_parser)."""
    p = world.pipeline
    p.quarantine, p.intermediate = aws.store("quarantine"), aws.store("intermediate")
    p.evidence, p.queue = aws.store("evidence"), aws.queue()
    aws.add_tenant(world.tenant)
    return world


def _drain(aws: Aws, world: World) -> list[StageOutcome]:
    outcomes: list[StageOutcome] = []
    consumers = [_consumer(aws, stage, world.pipeline) for stage in Stage]
    for consumer in consumers:
        consumer.outcomes = outcomes.append
    while any(consumer.poll() for consumer in consumers):
        pass
    return outcomes


def _upload(aws: Aws, world: World, data: bytes, content_type: str = "text/csv") -> UUID:
    record = world.core.register(world.tenant, content_type, len(data))
    aws.upload(record.object_key, data, content_type)
    return record.upload_id


def test_uploads_from_s3_event_to_outcome(cloud: World, aws: Aws, caplog: pytest.LogCaptureFixture) -> None:
    good, bad = _upload(aws, cloud, DATA), _upload(aws, cloud, eicar(), "text/plain")
    outcomes = _drain(aws, cloud)
    assert [(o.stage, o.status) for o in outcomes if o.upload_id == good] == [
        (Stage.SCAN, "forwarded"),
        (Stage.PARSE, "forwarded"),
        (Stage.DLP, "accepted"),
    ]
    record = cloud.core.uploads[good]
    assert record.cleaned is not None and aws.keys("evidence") == [record.cleaned.object_key]
    evidence = cloud.pipeline.evidence.get(record.cleaned.object_key, 10_000)
    assert b"4111111111111111" not in evidence and b"Anna" in evidence
    assert cloud.core.uploads[bad].stage == "rejected"
    assert aws.keys("quarantine") == aws.keys("intermediate") == []
    assert [_hidden_and_waiting(aws, q) for q in aws.queues] == [(0, 0)] * 6
    assert "ALERT" not in caplog.text


def test_a_repeated_event_changes_nothing(cloud: World, aws: Aws, caplog: pytest.LogCaptureFixture) -> None:
    upload = _upload(aws, cloud, DATA)
    [event] = aws.messages("scan")
    for _ in range(2):
        aws.sqs.send_message(QueueUrl=aws.queues["scan"], MessageBody=event["Body"])
    _drain(aws, cloud)
    aws.sqs.send_message(QueueUrl=aws.queues["scan"], MessageBody=event["Body"])
    _drain(aws, cloud)
    assert cloud.core.uploads[upload].stage == "accepted" and len(aws.keys("evidence")) == 1
    assert [aws.messages(f"{s.value}-dead") for s in Stage] == [[], [], []] and "ALERT" not in caplog.text


def test_a_tenant_without_a_key_fails_visibly(cloud: World, aws: Aws) -> None:
    aws.keys_file.write_text("{}")
    upload = _upload(aws, cloud, DATA)
    _drain(aws, cloud)
    record = cloud.core.uploads[upload]
    assert (record.stage, record.failure_reason) == ("failed", "tenant_key_missing")
    assert [aws.keys(kind) for kind in aws.buckets] == [[], [], []]


@pytest.mark.parametrize("stage", list(Stage))
def test_an_outage_of_core_loses_no_upload(cloud: World, aws: Aws, stage: Stage) -> None:
    """The stage gives up, but Core cannot be told: the message and the original stay."""
    cloud.pipeline.config = dataclasses.replace(cloud.pipeline.config, redelivers=True)
    upload = _upload(aws, cloud, DATA)
    for earlier in list(Stage)[: list(Stage).index(stage)]:
        assert _consumer(aws, earlier, cloud.pipeline).poll()
    cloud.core.unavailable_calls = 1000
    consumer = _consumer(aws, stage, cloud.pipeline, lease=Lease(2, 60))
    assert consumer.poll() and consumer.trouble == PLATFORM
    assert _hidden_and_waiting(aws, stage.value) == (1, 0) and len(aws.keys("quarantine")) == 1
    letters = [json.loads(m["Body"])["reason"] for m in aws.messages(f"{stage.value}-dead")]
    assert letters == (["accepted_ambiguous"] if stage is Stage.DLP else [])  # its copy may be unrecorded
    cloud.core.unavailable_calls = 0
    time.sleep(2.1)
    _drain(aws, cloud)
    record = cloud.core.uploads[upload]
    assert record.stage == "accepted" and record.cleaned is not None
    assert record.cleaned.object_key in aws.keys("evidence") and aws.keys("quarantine") == []


@pytest.mark.parametrize(
    "code", ["PIPELINE_UNAUTHENTICATED", "PIPELINE_FORBIDDEN", "PIPELINE_IDENTITY_NOT_PERMITTED"]
)
@pytest.mark.parametrize("stage", list(Stage))
def test_a_worker_that_core_refuses_loses_no_upload(cloud: World, aws: Aws, stage: Stage, code: str) -> None:
    cloud.pipeline.config = dataclasses.replace(cloud.pipeline.config, redelivers=True)
    _upload(aws, cloud, DATA)
    for earlier in list(Stage)[: list(Stage).index(stage)]:
        assert _consumer(aws, earlier, cloud.pipeline).poll()

    class Refused:
        def __getattr__(self, _name: str) -> Any:
            def call(*_: object, **__: object) -> object:
                raise IntakeRefusedError(code)

            return call

    refused: Any = Refused()
    cloud.pipeline.intakes = StageIntakes(refused, refused, refused)
    consumer = _consumer(aws, stage, cloud.pipeline)
    assert consumer.poll() and consumer.trouble == PLATFORM
    assert _hidden_and_waiting(aws, stage.value) == (1, 0) and len(aws.keys("quarantine")) == 1


@pytest.mark.parametrize(
    ("status", "reason", "trouble"),
    [
        ("failed", "storage_unavailable", PLATFORM),
        ("failed", "refused_dlp_ruleset_mismatch", PLATFORM),
        ("failed", "object_missing", PLATFORM),
        ("rejected", "scan_error", TENANT),
        ("failed", "tenant_key_missing", TENANT),
        ("failed", "refused_unknown_upload", TENANT),
        ("dropped", "duplicate", None),
        ("rejected", "malware", None),
        ("accepted", None, None),
    ],
)
def test_what_counts_as_trouble(
    aws: Aws, monkeypatch: pytest.MonkeyPatch, status: Any, reason: str | None, trouble: str | None
) -> None:
    _stage(monkeypatch, Stage.PARSE, lambda _p, m: StageOutcome(Stage.PARSE, m.upload_id, status, reason))
    aws.queue().send(Stage.PARSE, Message(UUID(UPLOAD), KEY, None, SHA))
    consumer = _consumer(aws, Stage.PARSE)
    assert consumer.poll() and consumer.trouble == trouble


def test_an_uncertain_evidence_copy_is_named_even_if_the_queue_is_down(
    cloud: World, aws: Aws, caplog: pytest.LogCaptureFixture
) -> None:
    cloud.pipeline.config = dataclasses.replace(cloud.pipeline.config, redelivers=True)
    _upload(aws, cloud, DATA)
    for stage in (Stage.SCAN, Stage.PARSE):
        assert _consumer(aws, stage, cloud.pipeline).poll()
    cloud.core.unavailable_calls = 1000
    aws.queues["dlp-dead"] += "-none"
    cloud.pipeline.queue = aws.queue()
    assert _consumer(aws, Stage.DLP, cloud.pipeline).poll()
    [copy] = aws.keys("evidence")
    assert copy in caplog.text and _hidden_and_waiting(aws, "dlp") == (1, 0)


def test_the_sweep_empties_the_buckets_after_a_lost_message(cloud: World, aws: Aws) -> None:
    upload = _upload(aws, cloud, DATA)
    for stage in (Stage.SCAN, Stage.PARSE):
        assert _consumer(aws, stage, cloud.pipeline).poll()
    assert len(aws.messages("dlp")) == 1  # lost
    assert len(aws.keys("quarantine")) == len(aws.keys("intermediate")) == 1
    cloud.core.hours = 13
    assert cloud.core.expire() == [upload]
    assert sweep(aws.store("quarantine"), aws.store("intermediate"), cloud.core) == SweepResult(1, 0)
    assert aws.keys("quarantine") == aws.keys("intermediate") == []


def test_a_dead_letter_names_the_upload_and_the_reason(aws: Aws, tmp_path: Path) -> None:
    world = make_world(tmp_path, _NoScanner())
    world.pipeline.queue = aws.queue()
    world.core.unavailable_calls = 100
    record = world.core.register(world.tenant, "text/csv", 1)
    outcome = stages.scan(world.pipeline, Message(record.upload_id, record.object_key))
    assert outcome.status == "failed"
    [dead] = aws.messages("scan-dead")
    assert json.loads(dead["Body"]) == {
        "uploadId": str(record.upload_id),
        "quarantineKey": record.object_key,
        "reason": "object_missing",
    }
