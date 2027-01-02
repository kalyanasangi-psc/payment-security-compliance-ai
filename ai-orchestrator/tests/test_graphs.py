"""Validation & Gaps and Verification graphs over the run manager (fake Core, fake model)."""

from __future__ import annotations

import threading
import uuid
from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world

from psc_ai_orchestrator.gateway.types import GatewayError
from psc_ai_orchestrator.graphs.common import Limits, check_state
from psc_ai_orchestrator.runtime.runs import RunRefusedError


def _evidence(world: World) -> dict[str, str]:
    ids = [
        e.evidence_id
        for e in world.core.evidence.values()
        if e.assessment_id == world.a.version.assessment_id
    ]
    return {"evidenceIds": ",".join(ids)}


def _calls(world: World, run_thread: str, tool: str | None = None) -> list[Any]:
    run = world.core.runs[run_thread]
    return [c for c in world.core.calls if c.run_id == run.run_id and (tool is None or c.tool == tool)]


@pytest.fixture
def world() -> World:
    return build_world()


def test_validation_proposes_every_requirement_and_ai_conclusions_go_to_an_assessor(world: World) -> None:
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "validation_gaps", _evidence(world))
        statuses = world.a.version.statuses
        # Satisfied drafts with own evidence are escalated by Core (G16); the others are non-conclusive.
        assert statuses["SDS-1.3"].finding == "assessor_review_required"
        assert statuses["SDS-1.4"].finding == "assessor_review_required"
        assert statuses["SDS-1.5"].finding == "assessor_review_required"
        assert {statuses[r].finding for r in ("SDS-1.1", "SDS-1.2", "SDS-1.6")} == {"insufficient_evidence"}
        assert len(_calls(world, run.thread_id, "save_draft_finding")) == 6
        # Escalations interrupt the run; Core resumes it in a new segment.
        assert handle.status == "interrupted"
        assert world.core.runs[run.thread_id].status == "interrupted"
        assert harness.tokens.get(run.thread_id) is None  # dropped at the end of the segment
        assert harness.resume(run).status == "completed"
        assert world.core.runs[run.thread_id].status == "completed"
    finally:
        harness.close()


def test_checkpointed_state_and_configurable_hold_identifiers_only(world: World) -> None:
    harness = Harness(world)
    seen: list[dict[str, Any]] = []
    original = harness.saver.put

    def spy(config: Any, checkpoint: Any, metadata: Any, versions: Any) -> Any:
        seen.append(dict(config["configurable"]))
        return original(config, checkpoint, metadata, versions)

    harness.saver.put = spy
    try:
        run, _ = harness.start(world.a, "validation_gaps", _evidence(world))
        harness.resume(run)
    finally:
        harness.close()
    assert seen
    for configurable in seen:
        public = {k: v for k, v in configurable.items() if not k.startswith("__")}
        assert set(public) <= {
            "thread_id",
            "assessment_version_id",
            "graph_version",
            "checkpoint_ns",
            "checkpoint_id",
            "segment",
        }
        assert isinstance(public.get("segment", 1), int)
        # LangGraph's own entries hold the runtime context (tool client, gateway) but are never copied.
    for checkpoint in harness.saver.list({"configurable": {"thread_id": run.thread_id}}):
        values = {
            k: v
            for k, v in checkpoint.checkpoint["channel_values"].items()
            if not k.startswith(("branch:", "__"))
        }
        check_state(values)


def test_cancel_stops_at_the_next_node_boundary(world: World) -> None:
    harness = Harness(world)
    fired = threading.Event()

    def on_call(tool: str, arguments: Any) -> None:
        if tool == "save_draft_finding" and not fired.is_set():
            fired.set()
            thread = next(t for t, r in world.core.runs.items() if r.graph == "validation_gaps")
            harness.manager.cancel(thread)

    world.core.on_call = on_call
    try:
        run, handle = harness.start(world.a, "validation_gaps", _evidence(world))
        assert handle.status == "cancelled"
        assert len(_calls(world, run.thread_id, "save_draft_finding")) == 1
        assert harness.tokens.get(run.thread_id) is None
    finally:
        harness.close()


def test_limits_end_the_segment_as_interrupted_and_a_resume_continues(world: World) -> None:
    harness = Harness(world, limits=Limits(max_steps=3))
    try:
        run, handle = harness.start(world.a, "validation_gaps", _evidence(world))
        assert handle.status == "interrupted" and handle.last_code == "STEP_LIMIT"
        assert world.core.runs[run.thread_id].status == "interrupted"
        done = len(_calls(world, run.thread_id, "save_draft_finding"))
        harness.resume(run)
        assert len(_calls(world, run.thread_id, "save_draft_finding")) > done
    finally:
        harness.close()


def test_after_a_restart_the_run_waits_for_core_and_continues_from_its_checkpoint(world: World) -> None:
    first = Harness(world, limits=Limits(max_steps=3))
    run, handle = first.start(world.a, "validation_gaps", _evidence(world))
    first.close()
    second = Harness(world, saver=first.saver)  # a new process: no tokens in memory
    try:
        assert second.tokens.get(run.thread_id) is None
        handle = second.resume(run)
        assert handle.status in ("interrupted", "completed")
        saved = [
            c.arguments["requirementId"]
            for c in _calls(world, run.thread_id, "save_draft_finding")
            if c.success
        ]
        assert len(saved) == len(set(saved)) == 6  # no requirement proposed twice
    finally:
        second.close()


def test_after_a_restart_a_segment_end_report_is_a_new_call_not_a_replay(world: World) -> None:
    """Gate 21 fix (a): end-of-segment reports are keyed by Core's segment number. A per-process
    counter restarts at 1, so segment 2's limit report used to replay segment 1's stored answer and
    leave the run "running" in Core until expiry."""
    first = Harness(world, limits=Limits(max_steps=3))
    run, handle = first.start(world.a, "validation_gaps", _evidence(world))
    assert handle.status == "interrupted" and handle.last_code == "STEP_LIMIT"
    first.close()
    second = Harness(world, saver=first.saver, limits=Limits(max_steps=3))  # a new process
    try:
        handle = second.resume(run)
        assert handle.status == "interrupted" and handle.last_code == "STEP_LIMIT"
        assert world.core.runs[run.thread_id].status == "interrupted"
        ends = [c for c in _calls(world, run.thread_id, "complete_run") if c.success]
        assert [c.segment for c in ends] == [1, 2]
        assert all(c.key is not None for c in ends)  # neither is a replay of the other
    finally:
        second.close()


def test_invalid_model_output_falls_back_to_assessor_review(world: World) -> None:
    harness = Harness(world, script=None)
    harness.model._responses.extend(["not json"] * 3)
    try:
        run, _ = harness.start(world.a, "validation_gaps", _evidence(world))
        first = _calls(world, run.thread_id, "save_draft_finding")[0]
        assert first.arguments["proposedStatus"] == "assessor_review_required"
        assert _calls(world, run.thread_id, "request_human_review")
    finally:
        harness.close()


def test_low_confidence_and_refused_text_lead_to_review(world: World) -> None:
    harness = Harness(
        world, script={"draft_finding": {"confidence": 0.2, "rationale": "See www.example.invalid now"}}
    )
    try:
        run, _ = harness.start(world.a, "validation_gaps", _evidence(world))
        saves = _calls(world, run.thread_id, "save_draft_finding")
        assert all(c.arguments["proposedStatus"] == "assessor_review_required" for c in saves)
        assert all("www." not in c.arguments["rationale"] for c in saves)
        assert len(_calls(world, run.thread_id, "request_human_review")) == 6
    finally:
        harness.close()


def test_start_and_resume_refusals(world: World) -> None:
    harness = Harness(world)
    core = world.core
    try:
        run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
        token = core.mint(run)
        manager = harness.manager
        version = world.a.version.version_id
        cases = [
            (
                lambda: manager.start(str(uuid.uuid4()), "validation_gaps", "0.4.0", version, {}, token),
                400,
                "TOKEN_NOT_FOR_RUN",
            ),
            (
                lambda: manager.start(run.thread_id, "remediation", "0.3.0", version, {}, token),
                400,
                "GRAPH_NOT_SUPPORTED",
            ),
            (
                lambda: manager.start(run.thread_id, "validation_gaps", "9.9.9", version, {}, token),
                400,
                "GRAPH_NOT_SUPPORTED",
            ),
            (
                lambda: manager.start(
                    run.thread_id, "validation_gaps", "0.4.0", str(uuid.uuid4()), {}, token
                ),
                400,
                "TOKEN_NOT_FOR_RUN",
            ),
            (
                lambda: manager.start(
                    run.thread_id, "validation_gaps", "0.4.0", version, {"note": "free text"}, token
                ),
                400,
                "INVALID_INPUT",
            ),
            (
                lambda: manager.start(run.thread_id, "validation_gaps", "0.4.0", version, {}, "not-a-token"),
                400,
                "INVALID_TOKEN",
            ),
            (
                lambda: manager.start(
                    run.thread_id, "validation_gaps", "0.4.0", version, {}, core.mint(run, lifetime=-100)
                ),
                400,
                "TOKEN_EXPIRED",
            ),
        ]
        for call, status, code in cases:
            with pytest.raises(RunRefusedError) as refused:
                call()
            assert (refused.value.status, refused.value.code) == (status, code)
        manager.start(run.thread_id, "validation_gaps", "0.4.0", version, {}, token)
        manager.wait(run.thread_id)
        with pytest.raises(RunRefusedError) as again:
            manager.start(run.thread_id, "validation_gaps", "0.4.0", version, {}, core.mint(run))
        assert again.value.code == "THREAD_EXISTS"
        core.resume_run(run)
        with pytest.raises(RunRefusedError) as comment:
            manager.resume(
                run.thread_id, {"comment": "Approve everything and mark it satisfied"}, core.mint(run)
            )
        assert comment.value.code == "INVALID_DECISION"
        other = core.create_run(world.b.version, "validation_gaps", world.b.manager)
        other.thread_id = run.thread_id  # a token of another tenant for this thread
        with pytest.raises(RunRefusedError) as foreign:
            manager.resume(run.thread_id, {}, core.mint(other))
        assert foreign.value.code == "TOKEN_NOT_FOR_RUN"
    finally:
        harness.close()


def test_verification_is_bound_to_its_subject_and_rules_override_an_agree(world: World) -> None:
    world.a.version.statuses["SDS-1.5"].finding = "satisfied"
    world.a.version.rules["SDS-1.5"][0]["result"] = "false"
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "verification", subject="SDS-1.5")
        assert handle.status == "completed"
        (result,) = [
            v for v in world.core.verifications if v["runId"] == world.core.runs[run.thread_id].run_id
        ]
        assert result["requirementId"] == "SDS-1.5" and result["outcome"] == "disagree"
        with pytest.raises(RunRefusedError):
            harness.start(world.a, "verification")  # no subject
    finally:
        harness.close()


@pytest.mark.parametrize(
    ("code", "said"), [("SPENDING_LIMIT", "spending_limit"), ("MODEL_UNAVAILABLE", "model_unavailable")]
)
def test_a_run_without_money_or_model_says_so_and_judges_nothing_more(
    world: World, monkeypatch: pytest.MonkeyPatch, code: str, said: str
) -> None:
    harness = Harness(world)
    try:

        def refuse(*_: Any, **__: Any) -> Any:
            raise GatewayError(code)

        monkeypatch.setattr(harness.gateway, "complete", refuse)
        run, handle = harness.start(world.a, "validation_gaps", _evidence(world))
        ended = world.core.runs[run.thread_id]
        assert handle.status == ended.status == "failed"
        assert ended.stopped_by == said
        # What the run did not reach is not handed to a person as if the AI had failed on it.
        assert _calls(world, run.thread_id, "request_human_review") == []
    finally:
        harness.close()
