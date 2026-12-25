"""Stage tests: scan -> parse -> dlp -> Core intake, locally, with a real ClamAV and the fake
Core intake (ADR-0010; FR-ING-04/05/09). Synthetic data only; card numbers use test issuer
ranges and are built at runtime."""

from __future__ import annotations

import dataclasses
import json
import signal
import subprocess  # noqa: S404 - a parser parent to kill
import sys
import time
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from conftest import Clamd, UnavailableScanner, World, make_world, sha256
from malicious_corpus import eicar, substituted_intermediate

from psc_evidence.pipeline.local import LocalObjectStore, LocalStageQueue
from psc_evidence.pipeline.parser import PARSER_VERSION
from psc_evidence.pipeline.ports import (
    DlpOutcome,
    IntakeRefusedError,
    IntakeUnavailableError,
    Message,
    QueueUnavailableError,
    Readable,
    RejectionStage,
    ScanResult,
    ScanVerdict,
    Stage,
    StoreUnavailableError,
)
from psc_evidence.pipeline.stages import (
    PipelineConfig,
    _scan_reason,
    dlp,
    parse,
    run_until_idle,
    scan,
    submit,
)
from psc_evidence.pipeline.sweep import sweep


def _luhn(body: str) -> str:
    total = 0
    for i, ch in enumerate(reversed(body)):
        d = int(ch) * (2 if i % 2 == 0 else 1)
        total += d - 9 if d > 9 else d
    return body + str((10 - total % 10) % 10)


def _test_pan() -> str:
    return _luhn("411111" + "000000123")  # test issuer range, Luhn-valid, built at runtime


def _accepted(world: World) -> tuple[object, bytes]:
    [upload_id] = world.core.accepted_uploads()
    record = world.core.uploads[upload_id]
    assert record.stage == "accepted" and record.cleaned is not None
    [key] = world.evidence.keys()
    assert key == record.cleaned.object_key
    assert key.startswith(f"{world.tenant}/{upload_id}/")
    data = world.evidence.get(key, 10_000_000)
    assert sha256(data) == record.cleaned.integrity_sha256
    assert world.quarantine.keys() == [] and world.intermediate.keys() == []
    return record.cleaned, data


def test_clean_csv_is_accepted(world: World) -> None:
    outcomes = world.run(b"control,owner,status\nCHG-1,ops,approved\nCHG-2,sec,approved\n", "text/csv")
    assert [o.status for o in outcomes] == ["forwarded", "forwarded", "accepted"]
    cleaned, data = _accepted(world)
    assert cleaned.dlp_outcome is DlpOutcome.CLEAN  # type: ignore[attr-defined]
    assert cleaned.redaction_count == 0 and cleaned.categories == ()  # type: ignore[attr-defined]
    assert cleaned.classification == "restricted"  # type: ignore[attr-defined]
    assert [t.step for t in cleaned.transformations] == ["parse"]  # type: ignore[attr-defined]
    assert json.loads(data)["units"][0]["content"][1] == ["CHG-1", "ops", "approved"]
    record = next(iter(world.core.uploads.values()))
    assert record.parser_version == PARSER_VERSION
    assert record.scanner_version and record.scanner_version.startswith("clamav-")
    # Each stage used only its own identity.
    used = {(c.identity, c.method) for c in world.core.calls}
    assert used == {
        ("scanner", "received"),
        ("scanner", "scanned"),
        ("parser", "parsed"),
        ("dlp", "accepted"),
    }


def test_pan_is_redacted_and_accepted(world: World) -> None:
    pan = _test_pan()
    outcomes = world.run(f"merchant,card_number\nsynthetic-store,{pan}\n".encode(), "text/csv")
    assert outcomes[-1].status == "accepted"
    cleaned, data = _accepted(world)
    assert cleaned.dlp_outcome is DlpOutcome.REDACTED  # type: ignore[attr-defined]
    assert cleaned.redaction_count >= 1 and "pan" in cleaned.categories  # type: ignore[attr-defined]
    assert [t.step for t in cleaned.transformations] == ["parse", "redact"]  # type: ignore[attr-defined]
    assert pan.encode() not in data and pan[6:].encode() not in data
    assert b"[REDACTED:pan]" in data


def test_track_data_is_rejected_with_only_the_hash(world: World) -> None:
    pan = _test_pan()
    original = f"swipe log\n;{pan}=2812101123456789?\n".encode()
    outcomes = world.run(original, "text/plain")
    final = outcomes[-1]
    assert (final.status, final.stage) == ("rejected", Stage.DLP)
    assert final.reason and final.reason.startswith("dlp_")
    record = next(iter(world.core.uploads.values()))
    assert (record.stage, record.rejection_stage, record.original_sha256) == (
        "rejected",
        "dlp",
        sha256(original),
    )
    assert world.leftovers() == []
    assert world.core.accepted_uploads() == []


def test_eicar_is_rejected_at_scan(world: World) -> None:
    outcomes = world.run(eicar(), "text/plain")
    assert [(o.stage, o.status, o.reason) for o in outcomes] == [(Stage.SCAN, "rejected", "malware_detected")]
    assert world.dlp.calls == 0 and world.leftovers() == []


def test_json_xml_and_zip_are_parsed(world: World) -> None:
    import io
    import zipfile

    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("config.json", json.dumps({"tls": {"min": "1.2"}}))
        archive.writestr("policy.xml", '<policy><rule id="r1">deny all inbound</rule></policy>')
        archive.writestr("notes/review.yaml", "reviewed: true\n")
    world.run(buffer.getvalue(), "application/zip")
    _, data = _accepted(world)
    units = {u["name"]: u for u in json.loads(data)["units"]}
    assert units["config.json"]["content"] == {"tls": {"min": "1.2"}}
    assert {"policy/rule/@id": "r1"} in units["policy.xml"]["content"]
    assert units["notes/review.yaml"]["format"] == "text"


def test_scanner_unavailable_retries_then_fails(tmp_path: Path) -> None:
    scanner = UnavailableScanner()
    world = make_world(tmp_path, scanner, PipelineConfig(backoff_seconds=0.25))
    outcomes = world.run(b"a,b\n", "text/csv")
    assert [(o.status, o.reason) for o in outcomes] == [("failed", "scanner_unavailable")]
    assert scanner.calls == 4  # one attempt and three retries
    assert world.sleeps == [0.25, 0.5, 1.0]
    record = next(iter(world.core.uploads.values()))
    assert (record.stage, record.failure_reason) == ("failed", "scanner_unavailable")
    assert world.leftovers() == []


def test_core_briefly_unavailable_is_retried(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    world.core.unavailable_calls = 2
    world.pipeline.queue.send(Stage.SCAN, Message(upload_id, key))
    outcomes = run_until_idle(world.pipeline)
    assert outcomes[-1].status == "accepted"
    assert len(world.sleeps) == 2


def test_message_with_a_foreign_key_is_dropped(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n", "text/csv")
    other = uuid4()
    forged = Message(other, key)  # key belongs to another upload
    for stage in (scan, parse, dlp):
        assert stage(world.pipeline, forged).status == "dropped"
    traversal = Message(upload_id, f"{world.tenant}/{upload_id}/../../etc")
    assert scan(world.pipeline, traversal).status == "dropped"
    assert world.core.calls == []
    assert world.quarantine.keys() == [key]


def test_object_larger_than_declared_is_refused_and_removed(world: World) -> None:
    outcomes = world.run(b"a,b\n1,2\n3,4\n", "text/csv", declared_size=4)
    assert [(o.status, o.reason) for o in outcomes] == [("failed", "refused_size_exceeds_declared")]
    assert world.leftovers() == []


def test_refused_acceptance_removes_the_evidence_copy(tmp_path: Path, clamd: Clamd) -> None:
    world = make_world(tmp_path, clamd.scanner)
    world.core._ruleset_version = "0.0.0-other"  # Core packages another rule set
    outcomes = world.run(b"a,b\n1,2\n", "text/csv")
    assert (outcomes[-1].status, outcomes[-1].reason) == ("failed", "refused_dlp_ruleset_mismatch")
    record = next(iter(world.core.uploads.values()))
    assert record.stage == "failed"
    assert world.leftovers() == []


def test_stage_order_refusal_is_dead_lettered_not_failed(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    # A parse message for an upload that was never scanned: not assumed harmless. It is dead-lettered
    # for an operator, and the upload is neither failed nor cleaned up.
    early = parse(world.pipeline, Message(upload_id, key, sha256=sha256(b"a,b\n1,2\n")))
    assert (early.status, early.reason) == ("dropped", "refused_stage_order")
    # The same when the early message fails before its report: here its hash does not match.
    failing = parse(world.pipeline, Message(upload_id, key, sha256="0" * 64))
    assert (failing.status, failing.reason) == ("dropped", "object_changed")
    assert [(s, r) for s, _, r in world.queue.dead_letters] == [
        (Stage.PARSE, "refused_stage_order"),
        (Stage.PARSE, "object_changed"),
    ]
    assert world.core.uploads[upload_id].stage == "created"
    assert world.quarantine.keys() == [key] and world.intermediate.keys() == []
    submit(world.pipeline, upload_id, key)
    assert run_until_idle(world.pipeline)[-1].status == "accepted"


HANDLERS = {Stage.SCAN: scan, Stage.PARSE: parse, Stage.DLP: dlp}


@pytest.mark.parametrize("restarted", [False, True], ids=["same-worker", "other-worker"])
@pytest.mark.parametrize(
    ("done", "repeated"),
    [(done, repeated) for done in range(1, 4) for repeated in range(1, done + 1)],
)
def test_a_repeated_message_changes_nothing(
    world: World, done: int, repeated: int, restarted: bool, caplog: pytest.LogCaptureFixture
) -> None:
    """After ``done`` stages, the message of stage ``repeated`` comes again (SQS delivers at least
    once). The upload is accepted once, with no operator alert and nothing left behind."""
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    messages: list[Message] = []
    for stage in list(Stage)[:done]:
        message = world.queue.receive(stage)
        assert message is not None
        messages.append(message)
        HANDLERS[stage](world.pipeline, message)
    worker = dataclasses.replace(world.pipeline) if restarted else world.pipeline
    HANDLERS[list(Stage)[repeated - 1]](worker, messages[repeated - 1])
    run_until_idle(worker)
    assert world.core.uploads[upload_id].stage == "accepted"
    assert len(world.evidence.keys()) == 1
    assert world.leftovers() == [f"evidence:{k}" for k in world.evidence.all_files()]
    assert world.queue.dead_letters == [] and "ALERT" not in caplog.text


class _DownStore(LocalObjectStore):
    def head(self, key: str) -> Any:
        raise StoreUnavailableError("down")


@pytest.mark.parametrize("stage", [Stage.SCAN, Stage.PARSE])
def test_a_repeat_that_fails_does_not_fail_the_upload(world: World, tmp_path: Path, stage: Stage) -> None:
    data = b"a,b\n1,2\n"
    upload_id, message = _to_dlp(world, data)
    broken = dataclasses.replace(world.pipeline, quarantine=_DownStore(tmp_path / "down"))
    repeat = Message(upload_id, message.quarantine_key, sha256=sha256(data))
    outcome = HANDLERS[stage](broken, repeat)
    assert (outcome.status, outcome.reason) == ("dropped", "duplicate")
    assert world.core.uploads[upload_id].stage == "parsed"
    assert world.quarantine.keys() == [message.quarantine_key]
    assert world.queue.dead_letters == []
    assert dlp(world.pipeline, message).status == "accepted"


def test_a_file_changed_before_a_repeat_alerts(world: World, caplog: pytest.LogCaptureFixture) -> None:
    data = b"a,b\n1,2\n"
    upload_id, message = _to_dlp(world, data)
    world.quarantine.put(message.quarantine_key, b"a,b\nreplaced,9\n", "text/csv")
    repeat = Message(upload_id, message.quarantine_key, sha256=sha256(data))
    outcome = parse(world.pipeline, repeat)
    assert (outcome.status, outcome.reason) == ("dropped", "object_changed")
    assert [(s, r) for s, _, r in world.queue.dead_letters] == [(Stage.PARSE, "object_changed")]
    assert "ALERT" in caplog.text
    # The first run's result does not depend on the file any more.
    assert world.core.uploads[upload_id].stage == "parsed"
    assert dlp(world.pipeline, message).status == "accepted"


def test_a_changed_file_alerts_after_the_outcome_too(world: World) -> None:
    data = b"a,b\n1,2\n"
    upload_id, message = _to_dlp(world, data)
    assert dlp(world.pipeline, message).status == "accepted"
    world.quarantine.put(message.quarantine_key, b"a,b\nreplaced,9\n", "text/csv")  # uploaded again
    parse(world.pipeline, Message(upload_id, message.quarantine_key, sha256=sha256(data)))
    assert [(s, r) for s, _, r in world.queue.dead_letters] == [(Stage.PARSE, "object_changed")]
    assert world.quarantine.keys() == [] and len(world.evidence.keys()) == 1


@pytest.mark.parametrize("stage", [Stage.SCAN, Stage.PARSE])
def test_a_lost_last_answer_does_not_strand_the_upload_silently(world: World, stage: Stage) -> None:
    """Core records the report of the last attempt, but the answer never arrives. Nobody has sent the
    next message then, so an operator must learn of it. A redelivery completes the upload."""
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    message = world.queue.receive(Stage.SCAN)
    if stage is Stage.PARSE:
        assert message is not None
        scan(world.pipeline, message)
        message = world.queue.receive(Stage.PARSE)
    assert message is not None
    view: Any = world.pipeline.intakes.scanner if stage is Stage.SCAN else world.pipeline.intakes.parser
    method = "scanned" if stage is Stage.SCAN else "parsed"
    real, attempts = getattr(view, method), []

    def lost(*args: Any) -> Any:
        attempts.append(args)
        if len(attempts) == world.pipeline.config.retries + 1:
            real(*args)
        raise IntakeUnavailableError("no answer")

    setattr(view, method, lost)
    assert HANDLERS[stage](world.pipeline, message).status == "dropped"
    assert world.core.uploads[upload_id].stage == method
    assert [s for s, _, _ in world.queue.dead_letters] == [stage]
    assert world.quarantine.keys() == [key]
    setattr(view, method, real)
    HANDLERS[stage](world.pipeline, message)
    assert run_until_idle(world.pipeline)[-1].status == "accepted"


def test_an_undeletable_evidence_copy_is_reported(world: World, tmp_path: Path) -> None:
    _, message = _to_dlp(world, b"a,b\n1,2\n")
    world.core._ruleset_version = "0.0.0-other"  # Core refuses the acceptance
    world.pipeline.evidence = _UndeletableStore(tmp_path / "stuck-evidence")
    dlp(world.pipeline, message)
    assert [(s, r) for s, _, r in world.queue.dead_letters] == [(Stage.DLP, "cleanup_failed")]


def test_a_retry_never_reports_a_deleted_evidence_object(
    world: World, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Core refuses, the copy goes, its last clean-up step fails, and Core then accepts the retry."""
    _, message = _to_dlp(world, b"a,b\n1,2\n")
    view, delete = world.pipeline.intakes.dlp, world.evidence.delete
    accepted, answers = view.accepted, [IntakeRefusedError("UNKNOWN_UPLOAD")]

    def report(upload: UUID, cleaned: Any) -> Any:
        if answers:
            raise answers.pop()
        return accepted(upload, cleaned)

    lost = [True] * 10

    def uncertain(key: str) -> None:
        delete(key)
        if lost:
            lost.pop()
            raise StoreUnavailableError("answer lost")

    def queue_down(*_: object) -> None:
        lost.clear()
        raise QueueUnavailableError("down")

    view.accepted = report  # type: ignore[method-assign]
    monkeypatch.setattr(world.evidence, "delete", uncertain)
    monkeypatch.setattr(world.queue, "dead_letter", queue_down)
    assert dlp(world.pipeline, message).status == "accepted"
    cleaned = world.core.uploads[message.upload_id].cleaned
    assert cleaned is not None and world.evidence.keys() == [cleaned.object_key]


def test_a_dlp_repeat_with_another_rule_set_is_quiet_after_acceptance(world: World) -> None:
    """Another worker accepts the upload; then Core is redeployed with a new rule set and refuses
    this worker's report before looking at the stage. The upload has its outcome."""
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    view = world.pipeline.intakes.dlp
    accepted = view.accepted
    calls: list[str] = []

    def redeployed(upload: UUID, cleaned: Any) -> Any:
        calls.append(cleaned.object_key)
        if len(calls) == 1:
            assert dlp(dataclasses.replace(world.pipeline), message).status == "accepted"
            raise IntakeRefusedError("DLP_RULESET_MISMATCH")
        return accepted(upload, cleaned)

    view.accepted = redeployed  # type: ignore[method-assign]
    assert dlp(world.pipeline, message).status == "dropped"
    assert world.core.uploads[upload_id].stage == "accepted"
    assert world.evidence.keys() == [calls[1]] and world.queue.dead_letters == []


def test_an_undecided_evidence_object_is_reported(world: World) -> None:
    """No answer to the first report, then a conflict: whether Core recorded the object is unknown,
    so it is kept, and the operator is told."""
    _, message = _to_dlp(world, b"a,b\n1,2\n")
    answers = [IntakeUnavailableError("no answer"), IntakeRefusedError("CONFLICTING_OUTCOME")]

    def refuse(upload: UUID, cleaned: Any) -> Any:
        raise answers.pop(0)

    world.pipeline.intakes.dlp.accepted = refuse  # type: ignore[method-assign]
    assert dlp(world.pipeline, message).status == "dropped"
    assert len(world.evidence.keys()) == 1
    assert "accepted_ambiguous" in [r for _, _, r in world.queue.dead_letters]


def test_a_repeat_that_fails_after_the_upload_failed_is_quiet(world: World) -> None:
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    world.core.as_identity("dlp").failed(upload_id, "timeout")
    world.intermediate.delete(message.intermediate_key or "")
    assert dlp(world.pipeline, message).status == "dropped"  # object_missing, another reason
    assert world.queue.dead_letters == [] and world.leftovers() == []


@pytest.mark.parametrize("answer_lost", [False, True])
def test_two_dlp_runs_at_once_leave_one_evidence_object(world: World, answer_lost: bool) -> None:
    """Another worker accepts the upload while this one is about to report."""
    upload_id, message = _to_dlp(world, f"card\n{_test_pan()}\n".encode())
    view = world.pipeline.intakes.dlp
    accepted = view.accepted
    calls: list[str] = []

    def slow(upload: UUID, cleaned: Any) -> Any:
        calls.append(cleaned.object_key)
        if len(calls) == 1:
            assert dlp(dataclasses.replace(world.pipeline), message).status == "accepted"
            if answer_lost:
                raise IntakeUnavailableError("no answer")
        return accepted(upload, cleaned)

    view.accepted = slow  # type: ignore[method-assign]
    outcome = dlp(world.pipeline, message)
    assert (outcome.status, outcome.reason) == ("dropped", "refused_already_accepted")
    recorded = world.core.uploads[upload_id].cleaned
    assert recorded is not None and recorded.object_key == calls[1] != calls[0]
    assert world.evidence.keys() == [recorded.object_key]
    assert world.queue.dead_letters == [] and world.quarantine.keys() == []


def test_duplicate_scan_in_the_same_worker_is_dropped_quietly(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    assert scan(world.pipeline, Message(upload_id, key)).status == "forwarded"
    again = scan(world.pipeline, Message(upload_id, key))
    assert (again.status, again.reason) == ("dropped", "duplicate")
    assert world.queue.dead_letters == []
    assert [o.status for o in run_until_idle(world.pipeline)] == ["forwarded", "accepted"]


def test_duplicate_parse_is_dropped_quietly(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    assert scan(world.pipeline, world.queue.receive(Stage.SCAN)).status == "forwarded"  # type: ignore[arg-type]
    parse_message = world.queue.receive(Stage.PARSE)
    assert parse_message is not None and parse_message.sha256 is not None
    assert parse(world.pipeline, parse_message).status == "forwarded"
    again = parse(world.pipeline, parse_message)  # redelivered: parsed is a no-op in Core
    assert (again.status, again.reason) == ("dropped", "duplicate")
    assert world.queue.dead_letters == []
    assert len(world.intermediate.keys()) == 1  # the duplicate's intermediate object is gone
    outcomes = run_until_idle(world.pipeline)
    assert [o.status for o in outcomes] == ["accepted"]
    assert world.leftovers() == [f"evidence:{k}" for k in world.evidence.all_files()]


@pytest.mark.parametrize("swapped", [True, False], ids=["swapped", "deleted"])
def test_original_changed_after_parse_never_reaches_the_evidence(world: World, swapped: bool) -> None:
    """The DLP stage may not read the original (ADR-0010 amendment 6), so it does not notice: the
    evidence comes from the scanned and parsed bytes, and a swapped file is deleted unread."""
    data = b"a,b\n1,2\n"
    upload_id, message = _to_dlp(world, data)
    if swapped:
        world.quarantine.put(message.quarantine_key, b"a,b\nswapped,9\n", "text/csv")
    else:
        world.quarantine.delete(message.quarantine_key)
    outcome = dlp(world.pipeline, message)
    assert outcome.status == "accepted" and world.core.accepted_uploads() == [upload_id]
    cleaned, stored = _accepted(world)
    assert b"swapped" not in stored
    assert cleaned.original_sha256 == sha256(data)  # type: ignore[attr-defined]
    assert world.quarantine.keys() == [] and world.intermediate.keys() == []


@pytest.mark.parametrize("data", [b"a,b\n1,2\n", b"note\nPIN: 4821\n"], ids=["accepted", "rejected"])
def test_forged_original_hash_is_caught_by_core(world: World, data: bytes) -> None:
    upload_id, message = _to_dlp(world, data, "text/plain")
    outcome = dlp(world.pipeline, dataclasses.replace(message, sha256="0" * 64))
    assert (outcome.status, outcome.reason) == ("failed", "refused_original_hash_mismatch")
    record = world.core.uploads[upload_id]
    assert record.stage == "failed" and record.cleaned is None
    assert world.leftovers() == []


def test_unscanned_content_with_forged_messages_is_caught_by_core(world: World) -> None:
    """The attack of ADR-0010 amendment 6's review: the original is replaced after a clean scan and
    the parse message names the new hash. The stage's own check passes; Core refuses the report, so
    there is no DLP message whose hash could be put back."""
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    scan(world.pipeline, world.queue.receive(Stage.SCAN))  # type: ignore[arg-type]
    message = world.queue.receive(Stage.PARSE)
    assert message is not None
    unscanned = b"a,b\nunscanned,9\n"
    world.quarantine.put(key, unscanned, "text/csv")
    outcome = parse(world.pipeline, dataclasses.replace(message, sha256=sha256(unscanned)))
    assert (outcome.status, outcome.reason) == ("failed", "refused_original_hash_mismatch")
    assert world.queue.receive(Stage.DLP) is None
    assert world.core.uploads[upload_id].stage == "failed"
    assert world.dlp.calls == 0 and world.leftovers() == []


def test_a_file_changed_between_two_scans_is_refused(world: World) -> None:
    """A clean replacement scanned again by another worker: Core still holds the first hash. The
    replacement goes no further, and an operator is alerted."""
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    message = world.queue.receive(Stage.SCAN)
    assert message is not None
    scan(world.pipeline, message)
    world.quarantine.put(key, b"a,b\nreplaced,9\n", "text/csv")
    second = dataclasses.replace(world.pipeline)  # another worker: remembers no forwarded messages
    again = scan(second, message)
    assert (again.status, again.reason) == ("dropped", "refused_conflicting_outcome")
    assert [(s, r) for s, _, r in world.queue.dead_letters] == [(Stage.SCAN, "refused_conflicting_outcome")]
    assert world.queue.receive(Stage.PARSE) is not None  # the first worker's message, and no other
    assert world.queue.receive(Stage.PARSE) is None
    # Even a forged parse message with the replacement's hash is refused.
    forged = Message(upload_id, key, sha256=sha256(b"a,b\nreplaced,9\n"))
    assert parse(world.pipeline, forged).reason == "refused_original_hash_mismatch"
    assert world.queue.receive(Stage.DLP) is None and world.dlp.calls == 0


def test_a_refusal_after_an_unanswered_acceptance_keeps_recorded_evidence(world: World) -> None:
    """Core records the acceptance but the answer is lost, and the repeated report is refused (for
    example by a redeployed Core with another rule set): the evidence must not be deleted."""
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    view = world.pipeline.intakes.dlp
    accepted, calls = view.accepted, []

    def answer_lost(upload: UUID, cleaned: Any) -> Any:
        calls.append(cleaned.object_key)
        if len(calls) == 1:
            accepted(upload, cleaned)
            raise IntakeUnavailableError("answer lost")
        raise IntakeRefusedError("DLP_RULESET_MISMATCH")

    view.accepted = answer_lost  # type: ignore[method-assign]
    dlp(world.pipeline, message)
    assert len(calls) == 2 and calls[0] == calls[1]
    assert world.core.uploads[upload_id].stage == "accepted"
    assert world.evidence.keys() == [calls[0]]
    assert "accepted_ambiguous" in [reason for _, _, reason in world.queue.dead_letters]


def test_a_refusal_after_an_unrecorded_acceptance_leaves_no_evidence(world: World) -> None:
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    world.core.unavailable_calls = 1
    forged = dataclasses.replace(message, sha256="0" * 64)
    assert dlp(world.pipeline, forged).status == "failed"
    assert world.core.uploads[upload_id].stage == "failed"
    assert world.evidence.keys() == []


def test_dlp_without_the_scanned_hash_is_refused(world: World) -> None:
    _, message = _to_dlp(world, b"a,b\n1,2\n")
    outcome = dlp(world.pipeline, dataclasses.replace(message, sha256=None))
    assert (outcome.status, outcome.reason) == ("failed", "object_changed")
    assert world.dlp.calls == 0 and world.leftovers() == []


def test_parse_without_the_scanned_hash_is_refused(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n", "text/csv")
    world.core.uploads[upload_id].stage = "scanned"
    outcome = parse(world.pipeline, Message(upload_id, key))
    assert (outcome.status, outcome.reason) == ("failed", "object_changed")


def test_accepted_reports_the_scanned_hash(world: World) -> None:
    data = b"a,b\n1,2\n"
    world.run(data, "text/csv")
    cleaned, _ = _accepted(world)
    assert cleaned.original_sha256 == sha256(data)  # type: ignore[attr-defined]


class _PartialScanner:
    """Reads only the first chunk, then claims clean: must not count as clean."""

    def version(self) -> str:
        return "partial-1"

    def scan(self, stream: Readable, max_bytes: int) -> ScanResult:
        stream.read(10)
        return ScanResult(ScanVerdict.CLEAN)


def test_clean_verdict_without_reading_every_byte_is_rejected(tmp_path: Path) -> None:
    world = make_world(tmp_path, _PartialScanner())
    outcomes = world.run(b"a,b\n" * 100, "text/csv")
    assert [(o.status, o.reason) for o in outcomes] == [("rejected", "scan_error")]


@pytest.mark.parametrize(
    ("detail", "reason"),
    [
        ("Eicar-Test-Signature", "malware_detected"),
        ("Heuristics.Limits.Exceeded.MaxFileSize", "scan_limit_exceeded"),
        ("Heuristics.Encrypted.Zip", "encrypted_content"),
        ("Heuristics.Broken.Executable", "scan_heuristic"),
    ],
)
def test_found_is_never_clean(detail: str, reason: str) -> None:
    assert _scan_reason(ScanResult(ScanVerdict.INFECTED, detail)) == reason
    assert _scan_reason(ScanResult(ScanVerdict.ERROR, "x")) == "scan_error"


class _Killed(BaseException):
    """Stands in for the process dying mid-stage (not caught by the stage's handlers)."""


def test_what_a_killed_stage_left_is_removed(world: World) -> None:
    # 1. A stage killed after writing its intermediate object.
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    scan(world.pipeline, world.queue.receive(Stage.SCAN))  # type: ignore[arg-type]
    parser_view = world.pipeline.intakes.parser

    def die(*_args: object) -> None:
        raise _Killed

    parser_view.parsed = die  # type: ignore[method-assign]
    with pytest.raises(_Killed):
        parse(world.pipeline, world.queue.receive(Stage.PARSE))  # type: ignore[arg-type]
    assert len(world.intermediate.keys()) == 1
    # 2. A parser parent SIGKILLed while its child ran: the work directory stays behind.
    script = (
        "import sys; from pathlib import Path; "
        "from psc_evidence.pipeline.parser import run_sandboxed; "
        "from psc_evidence.pipeline.limits import ParserLimits; "
        "run_sandboxed(b'x', 'text/plain', ParserLimits(wall_seconds=60), "
        "command=(sys.executable, '-I', '-c', 'import time; time.sleep(3)'), work_root=Path(sys.argv[1]))"
    )
    parent = subprocess.Popen([sys.executable, "-I", "-c", script, str(world.work_root)])  # noqa: S603
    deadline = time.monotonic() + 30
    while not any(world.work_root.iterdir()) and time.monotonic() < deadline:
        time.sleep(0.05)
    parent.send_signal(signal.SIGKILL)
    parent.wait()
    assert any(world.work_root.iterdir())
    # A recent work directory is kept (it may belong to a running stage); an old one is removed.
    assert world.pipeline.startup() == 0
    removed = world.pipeline.startup(now=time.time() + 3 * world.pipeline.config.parser_limits.wall_seconds)
    assert removed >= 1 and list(world.work_root.iterdir()) == []
    # The worker never removes stored objects by age: a queued message may need them. The sweeper does.
    assert len(world.intermediate.keys()) == 1
    world.core.hours = 13
    world.core.expire()
    assert sweep(world.quarantine, world.intermediate, world.core).cleaned == 1
    assert world.leftovers() == []


def test_intermediate_key_of_another_upload_is_refused(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n", "text/csv")
    other = f"{world.tenant}/{uuid4()}/parsed-01"
    assert dlp(world.pipeline, Message(upload_id, key, other)).status == "dropped"
    unknown = f"{world.tenant}/{upload_id}/parsed-17"  # a name the sweeper would not delete
    assert dlp(world.pipeline, Message(upload_id, key, unknown)).status == "dropped"
    assert dlp(world.pipeline, Message(upload_id, key, None)).status == "dropped"
    assert world.core.calls == [] and world.quarantine.keys() == [key]


class _FlakyQueue(LocalStageQueue):
    """Fails the first send to ``stage`` with ``error``."""

    def __init__(self, stage: Stage, error: BaseException) -> None:
        super().__init__()
        self._stage = stage
        self._error: BaseException | None = error

    def send(self, stage: Stage, message: Message) -> None:
        if stage is self._stage and self._error is not None:
            error, self._error = self._error, None
            raise error
        super().send(stage, message)


@pytest.mark.parametrize("stage", [Stage.PARSE, Stage.DLP])
def test_send_failing_once_does_not_strand_the_upload(tmp_path: Path, clamd: Clamd, stage: Stage) -> None:
    world = make_world(tmp_path, clamd.scanner)
    world.pipeline.queue = world.queue = _FlakyQueue(stage, QueueUnavailableError("down"))
    outcomes = world.run(b"a,b\n1,2\n", "text/csv")
    assert outcomes[-1].status == "accepted"
    methods = [c.method for c in world.core.calls]
    assert methods.count("scanned") == 1 and methods.count("parsed") == 1  # intake not redone
    assert world.sleeps == [0.0]
    assert [f for f in world.leftovers() if not f.startswith("evidence:")] == []


@pytest.mark.parametrize("stage", [Stage.PARSE, Stage.DLP])
def test_crash_between_intake_and_send_progresses_on_redelivery(
    tmp_path: Path, clamd: Clamd, stage: Stage
) -> None:
    world = make_world(tmp_path, clamd.scanner)
    world.pipeline.queue = world.queue = _FlakyQueue(stage, _Killed())
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    with pytest.raises(_Killed):
        run_until_idle(world.pipeline)
    # The worker died after Core recorded the report but before the next message was sent.
    # A fresh worker gets the same message again (at-least-once delivery) and must forward it.
    previous = Stage.SCAN if stage is Stage.PARSE else Stage.PARSE
    redelivered = Message(upload_id, key, sha256=sha256(b"a,b\n1,2\n"))
    fresh = dataclasses.replace(world.pipeline)
    first = {Stage.SCAN: scan, Stage.PARSE: parse}[previous](fresh, redelivered)
    assert first.status == "forwarded"
    outcomes = run_until_idle(fresh)
    assert outcomes[-1].status == "accepted"
    assert world.core.uploads[upload_id].stage == "accepted"


class _DownQueue(LocalStageQueue):
    """Sending to ``stage`` never works."""

    def __init__(self, stage: Stage) -> None:
        super().__init__()
        self._stage = stage

    def send(self, stage: Stage, message: Message) -> None:
        if stage is self._stage:
            raise QueueUnavailableError("down")
        super().send(stage, message)


@pytest.mark.parametrize("stage", [Stage.PARSE, Stage.DLP])
def test_a_message_that_cannot_be_sent_fails_the_upload(tmp_path: Path, clamd: Clamd, stage: Stage) -> None:
    world = make_world(tmp_path, clamd.scanner)
    world.pipeline.queue = world.queue = _DownQueue(stage)
    outcomes = world.run(b"a,b\n1,2\n", "text/csv")
    assert outcomes[-1].status == "failed"
    record = next(iter(world.core.uploads.values()))
    assert record.stage == "failed"
    assert world.core.calls[-1].arguments["handover"] is True
    assert world.leftovers() == [] and world.queue.dead_letters == []


@pytest.mark.parametrize("stage", [Stage.SCAN, Stage.PARSE])
def test_a_repeat_that_cannot_send_leaves_the_upload_alone(world: World, stage: Stage) -> None:
    """Another worker may have sent the message already, so this is for an operator to decide."""
    data = b"a,b\n1,2\n"
    upload_id, key = world.upload(data, "text/csv")
    submit(world.pipeline, upload_id, key)
    message = world.queue.receive(Stage.SCAN)
    assert message is not None
    scan(world.pipeline, message)
    if stage is Stage.PARSE:
        message = world.queue.receive(Stage.PARSE)
        assert message is not None
        parse(world.pipeline, message)
    before = world.core.uploads[upload_id].stage
    known = set(world.intermediate.keys())
    down = _DownQueue(Stage.PARSE if stage is Stage.SCAN else Stage.DLP)
    outcome = HANDLERS[stage](dataclasses.replace(world.pipeline, queue=down), message)
    assert outcome.status == "dropped"
    assert [s for s, _, _ in down.dead_letters] == [stage]
    # The operator learns which intermediate object this run left.
    left = set(world.intermediate.keys()) - known
    assert left == ({down.dead_letters[0][1].intermediate_key} if stage is Stage.PARSE else set())
    assert world.core.uploads[upload_id].stage == before and world.quarantine.keys() == [key]
    assert run_until_idle(world.pipeline)[-1].status == "accepted"


def test_oversize_object_is_refused_unread(tmp_path: Path, clamd: Clamd) -> None:
    world = make_world(tmp_path, clamd.scanner, PipelineConfig(scan_max_bytes=64, backoff_seconds=0.0))
    outcomes = world.run(b"a" * 65, "text/plain")
    assert [(o.status, o.reason) for o in outcomes] == [("failed", "too_large")]
    record = next(iter(world.core.uploads.values()))
    assert (record.stage, record.received_sha256) == ("failed", None)  # never hashed or received
    assert world.leftovers() == []


class _UndeletableStore(LocalObjectStore):
    def delete(self, key: str) -> None:
        raise StoreUnavailableError("down")


def test_cleanup_failure_is_dead_lettered_with_its_stage(tmp_path: Path, clamd: Clamd) -> None:
    world = make_world(tmp_path, clamd.scanner)
    stuck = _UndeletableStore(tmp_path / "stuck")
    world.pipeline.quarantine = world.quarantine = stuck
    world.run(eicar(), "text/plain")
    assert [(s, r) for s, _, r in world.queue.dead_letters] == [(Stage.SCAN, "cleanup_failed")]


def test_rejection_with_another_hash_is_refused(world: World) -> None:
    upload_id, _ = world.upload(b"a", "text/plain")
    view = world.core.as_identity("dlp")
    world.core.uploads[upload_id].stage = "parsed"
    world.core.uploads[upload_id].received_sha256 = "a" * 64
    with pytest.raises(IntakeRefusedError) as refused:
        view.rejected(upload_id, RejectionStage.DLP, "dlp_prohibited_content", "b" * 64)
    assert refused.value.code == "ORIGINAL_HASH_MISMATCH"


def _to_dlp(world: World, data: bytes, content_type: str = "text/csv") -> tuple[UUID, Message]:
    """Runs scan and parse; returns the DLP message (not yet processed)."""
    upload_id, key = world.upload(data, content_type)
    submit(world.pipeline, upload_id, key)
    scan(world.pipeline, world.queue.receive(Stage.SCAN))  # type: ignore[arg-type]
    parse(world.pipeline, world.queue.receive(Stage.PARSE))  # type: ignore[arg-type]
    message = world.queue.receive(Stage.DLP)
    assert message is not None and message.intermediate_key and message.intermediate_sha256
    return upload_id, message


def test_parsed_reports_the_intermediate_hash(world: World) -> None:
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    stored = world.intermediate.get(message.intermediate_key or "", 10_000_000)
    assert sha256(stored) == message.intermediate_sha256
    assert world.core.uploads[upload_id].intermediate_sha256 == message.intermediate_sha256
    dlp(world.pipeline, message)
    cleaned, _ = _accepted(world)
    assert cleaned.input_sha256 == message.intermediate_sha256  # type: ignore[attr-defined]


def test_intermediate_swapped_before_dlp_is_refused(world: World) -> None:
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    world.intermediate.put(message.intermediate_key or "", substituted_intermediate(), "application/json")
    outcome = dlp(world.pipeline, message)
    assert (outcome.status, outcome.reason) == ("failed", "object_changed")
    assert world.dlp.calls == 0 and world.core.accepted_uploads() == []
    assert world.leftovers() == []


def test_forged_intermediate_hash_is_caught_by_core(world: World) -> None:
    upload_id, message = _to_dlp(world, b"a,b\n1,2\n")
    forged = substituted_intermediate()
    world.intermediate.put(message.intermediate_key or "", forged, "application/json")
    # The message is rewritten too, so the stage's own check passes; Core still holds the hash
    # the parser reported and refuses the acceptance.
    outcome = dlp(world.pipeline, dataclasses.replace(message, intermediate_sha256=sha256(forged)))
    assert (outcome.status, outcome.reason) == ("failed", "refused_input_hash_mismatch")
    record = world.core.uploads[upload_id]
    assert record.stage == "failed" and record.cleaned is None
    assert world.leftovers() == []


def test_redelivered_parse_reports_the_same_intermediate_hash(world: World) -> None:
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    scan(world.pipeline, world.queue.receive(Stage.SCAN))  # type: ignore[arg-type]
    parse_message = world.queue.receive(Stage.PARSE)
    assert parse_message is not None
    parse(world.pipeline, parse_message)
    first = world.queue.receive(Stage.DLP)
    fresh = dataclasses.replace(world.pipeline)  # another worker gets the same parse message
    assert parse(fresh, parse_message).status == "forwarded"
    second = world.queue.receive(Stage.DLP)
    assert first is not None and second is not None
    assert first.intermediate_key != second.intermediate_key
    assert first.intermediate_sha256 == second.intermediate_sha256  # Core sees a replay
    assert world.queue.dead_letters == []


def test_core_parsed_needs_one_intermediate_hash(world: World) -> None:
    upload_id, _ = world.upload(b"a", "text/plain")
    world.core.uploads[upload_id].stage = "scanned"
    world.core.uploads[upload_id].received_sha256 = "c" * 64
    view = world.core.as_identity("parser")
    with pytest.raises(IntakeRefusedError) as missing:
        view.parsed(upload_id, PARSER_VERSION, "not-a-hash", "c" * 64)
    assert missing.value.code == "INVALID_INPUT"
    assert view.parsed(upload_id, PARSER_VERSION, "a" * 64, "c" * 64).changed
    assert not view.parsed(upload_id, PARSER_VERSION, "a" * 64, "c" * 64).changed
    with pytest.raises(IntakeRefusedError) as other:
        view.parsed(upload_id, PARSER_VERSION, "b" * 64, "c" * 64)
    assert other.value.code == "CONFLICTING_OUTCOME"
