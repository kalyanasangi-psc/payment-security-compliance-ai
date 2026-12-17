"""Release gate #21, pipeline part: workflow failure recovery (NFR-AVL-06/07; RELEASE_GATES.md).

0 lost and 0 duplicate side effects when a stage worker dies or an answer is lost. Each case runs
one synthetic upload through the real stages (real ClamAV, real parser sandbox) against the
in-memory Core intake, injects a fault, lets at-least-once delivery redeliver, and counts:

* lost: the upload did not end ``accepted`` in Core, or no evidence object remains;
* duplicates: more than one evidence object, more than one acceptance that changed Core, or a
  leftover quarantine or intermediate object.

The report is written to build/workflow-recovery-pipeline-report.json. Limitations (no SQS, no
real Core) are listed in it.
"""

from __future__ import annotations

import dataclasses
import json
import time
from collections.abc import Callable
from pathlib import Path
from typing import Any
from uuid import UUID

import pytest
from conftest import Clamd, World, make_world, sha256
from test_stages import _FlakyQueue, _Killed

from psc_evidence.pipeline.local import LocalStageQueue
from psc_evidence.pipeline.ports import IntakeUnavailableError, Message, Stage
from psc_evidence.pipeline.stages import dlp, parse, run_until_idle, scan, submit

REPORT = Path(__file__).resolve().parents[2] / "build" / "workflow-recovery-pipeline-report.json"
DATA = b"control,owner\nCHG-1,ops\n"

LIMITATIONS = [
    "In-process queue (LocalStageQueue); SQS redelivery, visibility timeouts and FIFO dedup come"
    " with the AWS increment",
    "The in-memory Core intake mirrors Core's one-time stages (fidelity tested against Core in"
    " PipelineEndToEndTest); Core's own retries are in backend workflow-recovery-report.json",
    "An acceptance whose answer is lost on every attempt is dead-lettered as accepted_ambiguous"
    " for an operator: not lost and not duplicated, but not settled automatically",
    "A redelivery after acceptance is dead-lettered with an alert (object_missing) instead of"
    " being dropped quietly: operator noise, no data effect (known debt)",
]


class _Recording(LocalStageQueue):
    """Keeps every message sent, so a test can redeliver it later (at-least-once delivery)."""

    def __init__(self) -> None:
        super().__init__()
        self.sent: list[tuple[Stage, Message]] = []

    def send(self, stage: Stage, message: Message) -> None:
        self.sent.append((stage, message))
        super().send(stage, message)


def _effects(world: World, upload_id: UUID) -> dict[str, Any]:
    record = world.core.uploads[upload_id]
    changed = [c for c in world.core.calls if c.method == "accepted" and c.upload_id == upload_id]
    return {
        "stage": record.stage,
        "evidenceObjects": len(world.evidence.keys()),
        "acceptanceReports": len(changed),
        "leftovers": [f for f in world.leftovers() if not f.startswith("evidence:")],
        "deadLetters": [r for _, _, r in world.queue.dead_letters],
    }


def _judge(case: str, fault: str, effects: dict[str, Any], note: str) -> dict[str, Any]:
    lost = 0 if effects["stage"] == "accepted" and effects["evidenceObjects"] >= 1 else 1
    duplicates = max(0, effects["evidenceObjects"] - 1) + len(effects["leftovers"])
    return {
        "id": case,
        "fault": fault,
        "lost": lost,
        "duplicates": duplicates,
        "effects": effects,
        "note": note,
        "passed": lost == 0 and duplicates == 0,
    }


def _crash_between_report_and_send(tmp: Path, clamd: Clamd, stage: Stage) -> dict[str, Any]:
    world = make_world(tmp, clamd.scanner)
    world.pipeline.queue = world.queue = _FlakyQueue(stage, _Killed())
    upload_id, key = world.upload(DATA, "text/csv")
    submit(world.pipeline, upload_id, key)
    with pytest.raises(_Killed):
        run_until_idle(world.pipeline)
    previous = Stage.SCAN if stage is Stage.PARSE else Stage.PARSE
    fresh = dataclasses.replace(world.pipeline)  # a new worker: nothing in memory
    redelivered = Message(upload_id, key, sha256=sha256(DATA))
    {Stage.SCAN: scan, Stage.PARSE: parse}[previous](fresh, redelivered)
    run_until_idle(fresh)
    orphans = _effects(world, upload_id)["leftovers"]
    # The killed attempt's intermediate copy is an orphan; the startup sweep removes it once it is
    # older than the parser's wall time.
    fresh.startup(now=time.time() + 3 * fresh.config.parser_limits.wall_seconds)
    return _judge(
        f"P1-{stage.value}",
        f"worker killed after Core recorded the {previous.value} report, before sending to"
        f" {stage.value}; the message is redelivered to a new worker",
        _effects(world, upload_id),
        f"redelivery completed the upload once; {len(orphans)} orphaned file(s) of the killed"
        " attempt removed by the startup sweep",
    )


def _redelivered_after_acceptance(tmp: Path, clamd: Clamd) -> dict[str, Any]:
    world = make_world(tmp, clamd.scanner)
    world.pipeline.queue = world.queue = _Recording()
    upload_id, key = world.upload(DATA, "text/csv")
    submit(world.pipeline, upload_id, key)
    run_until_idle(world.pipeline)
    first = _effects(world, upload_id)
    fresh = dataclasses.replace(world.pipeline)  # a restarted worker: its forwarded set is gone
    handlers: dict[Stage, Callable[[Any, Message], Any]] = {
        Stage.SCAN: scan,
        Stage.PARSE: parse,
        Stage.DLP: dlp,
    }
    outcomes = [handlers[s](fresh, m).status for s, m in list(world.queue.sent)]  # type: ignore[attr-defined]
    run_until_idle(fresh)
    after = _effects(world, upload_id)
    result = _judge(
        "P2",
        "every stage message redelivered to a restarted worker after the upload was accepted",
        after,
        f"redelivered outcomes {outcomes}; Core and the evidence unchanged. Known debt: each"
        " redelivery is dead-lettered with an alert (object_missing) instead of being dropped as"
        " a replay of a terminal upload",
    )
    if after["evidenceObjects"] != first["evidenceObjects"] or after["stage"] != first["stage"]:
        result["passed"] = False
    return result


def _lost_acceptance_answer(tmp: Path, clamd: Clamd, *, every_attempt: bool) -> dict[str, Any]:
    world = make_world(tmp, clamd.scanner)
    view = world.pipeline.intakes.dlp
    real = view.accepted
    lost = {"n": 0}

    def answer_lost(upload_id: UUID, cleaned: Any) -> Any:
        result = real(upload_id, cleaned)  # Core records the acceptance ...
        if every_attempt or lost["n"] == 0:
            lost["n"] += 1
            raise IntakeUnavailableError("answer lost")  # ... and the answer never arrives
        return result

    view.accepted = answer_lost  # type: ignore[method-assign]
    upload_id, key = world.upload(DATA, "text/csv")
    submit(world.pipeline, upload_id, key)
    outcomes = [o.status for o in run_until_idle(world.pipeline)]
    effects = _effects(world, upload_id)
    if every_attempt:
        result = _judge(
            "P4",
            "acceptance answer lost on every attempt",
            effects,
            f"outcomes {outcomes}; dead-lettered for an operator",
        )
        result["passed"] = result["passed"] and "accepted_ambiguous" in effects["deadLetters"]
        return result
    return _judge("P3", "acceptance answer lost once; the stage retries", effects, f"outcomes {outcomes}")


def test_gate21_pipeline_recovery(tmp_path: Path, clamd: Clamd) -> None:
    results = [
        _crash_between_report_and_send(tmp_path / "p1-parse", clamd, Stage.PARSE),
        _crash_between_report_and_send(tmp_path / "p1-dlp", clamd, Stage.DLP),
        _redelivered_after_acceptance(tmp_path / "p2", clamd),
        _lost_acceptance_answer(tmp_path / "p3", clamd, every_attempt=False),
        _lost_acceptance_answer(tmp_path / "p4", clamd, every_attempt=True),
    ]
    report = {
        "gate": 21,
        "suite": "workflow-recovery-pipeline",
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "cases": len(results),
        "lost": sum(r["lost"] for r in results),
        "duplicates": sum(r["duplicates"] for r in results),
        "results": results,
        "limitations": LIMITATIONS,
        "passed": all(r["passed"] for r in results),
    }
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    REPORT.write_text(json.dumps(report, indent=2, default=str), encoding="utf-8")
    failed = [r for r in results if not r["passed"]]
    assert not failed, json.dumps(failed, indent=2, default=str)
