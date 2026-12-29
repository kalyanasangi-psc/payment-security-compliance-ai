"""ADR-0003 amendment 2, increment R2: the AI service's side of resuming a run whose worker was lost.

An old execution (a "zombie") is kept alive by holding the fake model; the tests then stop it, resume
over it, shut the service down, or take its token away, and check that it can neither use a later
segment's token, nor write, close or report for a segment that is no longer its own, and that the
thread stays open and resumable. Fake Core and fake model only; synthetic data.
"""

from __future__ import annotations

import threading
import time
import uuid
from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world

from psc_ai_orchestrator.checkpoint.memory import MemoryCheckpointSaver
from psc_ai_orchestrator.checkpoint.saver import CheckpointFencedError
from psc_ai_orchestrator.core.client import RunNotActiveError
from psc_ai_orchestrator.core.models import ProposalVerdict, SaveDraftFindingInput
from psc_ai_orchestrator.runtime.runs import RunRefusedError


@pytest.fixture
def world() -> World:
    return build_world()


def _evidence(world: World) -> dict[str, str]:
    ids = [
        e.evidence_id
        for e in world.core.evidence.values()
        if e.assessment_id == world.a.version.assessment_id
    ]
    return {"evidenceIds": ",".join(ids)}


def _start_held(harness: Harness, world: World) -> tuple[Any, threading.Event]:
    """Starts a run whose first model call blocks until the returned event is set."""
    hold = threading.Event()
    harness.model.hold = hold
    core = world.core
    run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
    harness.manager.start(
        run.thread_id,
        "validation_gaps",
        "0.3.0",
        world.a.version.version_id,
        _evidence(world),
        core.mint(run),
    )
    deadline = time.monotonic() + 10
    while harness.model.calls == 0 and time.monotonic() < deadline:
        handle = harness.manager.get(run.thread_id)
        if handle is not None and handle.status == "running" and _waiting(harness):
            break
        time.sleep(0.01)
    return run, hold


def _waiting(harness: Harness) -> bool:
    return any(t.name.startswith("run") for t in threading.enumerate())


def _successful_saves(world: World, run: Any) -> list[str]:
    return [
        c.arguments["requirementId"]
        for c in world.core.calls
        if c.run_id == world.core.runs[run.thread_id].run_id and c.tool == "save_draft_finding" and c.success
    ]


def test_a_stopped_segment_keeps_its_thread_and_the_resume_continues(world: World) -> None:
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)  # the execution is inside the held model call
        assert harness.manager.stop(run.thread_id, 1) is False  # STOPPING: it still runs
        info = harness.saver.thread(run.thread_id)
        assert info is not None and info.stopped and not info.closed
        hold.set()
        handle = harness.manager.wait(run.thread_id)
        assert handle.status == "awaiting_resume" and handle.last_code in ("STOPPED", "CHECKPOINT_FENCED")
        assert harness.manager.stop(run.thread_id, 1) is True  # confirmed now
        assert harness.saver.thread(run.thread_id).closed is False
        # Core resumes the lost run: the next segment continues from the checkpoint.
        harness.model.hold = None
        handle = harness.resume(run)
        assert handle.status in ("interrupted", "completed")
        saves = _successful_saves(world, run)
        assert len(saves) == len(set(saves))  # no requirement proposed twice
    finally:
        harness.model.hold = None
        harness.close()


def test_a_stopped_execution_still_reports_what_its_last_model_call_cost(world: World) -> None:
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        harness.manager.cancel(run.thread_id)
        world.core.runs[run.thread_id].status = "cancelled"
        before = len(world.core.calls)
        hold.set()
        assert harness.manager.wait(run.thread_id).status == "cancelled"
        after = world.core.calls[before:]
        assert [(c.tool, c.success) for c in after] == [("record_ai_call", True)]
    finally:
        harness.model.hold = None
        harness.close()


def test_a_resume_that_meets_the_old_execution_is_refused_and_stops_it(world: World) -> None:
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        world.core.resume_run(run)
        with pytest.raises(RunRefusedError) as refused:
            harness.manager.resume(run.thread_id, {}, world.core.mint(run))
        assert (refused.value.status, refused.value.code) == (409, "PREVIOUS_SEGMENT_ACTIVE")
        hold.set()
        handle = harness.manager.wait(run.thread_id)
        assert handle.status == "awaiting_resume"
        # Once the old execution has returned, the same resume succeeds.
        harness.model.hold = None
        harness.manager.resume(run.thread_id, {}, world.core.mint(run))
        handle = harness.manager.wait(run.thread_id)
        assert handle.status in ("interrupted", "completed")
    finally:
        harness.model.hold = None
        harness.close()


def test_an_old_execution_never_uses_or_drops_a_later_segments_token(world: World) -> None:
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        # Core resumed the run meanwhile (another process took it): the store holds segment 2's token.
        world.core.resume_run(run)
        fresh = world.core.mint(run)
        from psc_ai_orchestrator.tokens import OboToken

        harness.tokens.put(run.thread_id, OboToken(fresh))
        hold.set()
        handle = harness.manager.wait(run.thread_id)
        assert handle.status == "awaiting_resume"
        assert handle.last_code in ("SEGMENT_SUPERSEDED", "RUN_NOT_ACTIVE")
        current = harness.tokens.get(run.thread_id)
        assert current is not None and current.claims.segment == 2  # not dropped by the old one
        # The old execution made no call with segment 2's token.
        assert all(
            c.segment == 1 for c in world.core.calls if c.run_id == world.core.runs[run.thread_id].run_id
        )
    finally:
        harness.model.hold = None
        harness.close()


def test_shutdown_stops_executions_without_closing_their_threads(world: World) -> None:
    first = Harness(world)
    run, hold = _start_held(first, world)
    time.sleep(0.2)
    closer = threading.Thread(target=first.close)
    closer.start()
    time.sleep(0.1)
    hold.set()
    closer.join(timeout=30)
    first.model.hold = None
    info = first.saver.thread(run.thread_id)
    assert info is not None and not info.closed  # resumable, unlike a cancel
    assert first.manager.get(run.thread_id).status == "awaiting_resume"
    second = Harness(world, saver=first.saver)  # a restarted process
    try:
        handle = second.resume(run)
        assert handle.status in ("interrupted", "completed")
    finally:
        second.close()


def test_run_not_active_ends_the_segment_without_a_partial_result(world: World) -> None:
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        # Core ended the run meanwhile (its deadline passed): every further call is RUN_NOT_ACTIVE.
        world.core.runs[run.thread_id].status = "interrupted"
        hold.set()
        handle = harness.manager.wait(run.thread_id)
        assert (handle.status, handle.last_code) == ("awaiting_resume", "RUN_NOT_ACTIVE")
        assert harness.saver.thread(run.thread_id).closed is False
        own = [c for c in world.core.calls if c.run_id == world.core.runs[run.thread_id].run_id]
        # The refusal ended the segment: nothing escalated or reported after it.
        assert not any(c.tool in ("request_human_review", "complete_run") for c in own)
        assert any(a.get("reason") == "run_not_running" for a in world.core.audit)
    finally:
        harness.model.hold = None
        harness.close()


def test_a_reused_key_with_another_body_is_the_committed_call(world: World) -> None:
    harness = Harness(world)
    try:
        run, _ = harness.start(world.a, "validation_gaps", _evidence(world))
        world.core.resume_run(run)
        from psc_ai_orchestrator.tokens import OboToken

        harness.tokens.put(run.thread_id, OboToken(world.core.mint(run)))
        requirement = next(iter(world.a.version.statuses))
        draft = {
            "requirementId": requirement,
            "proposedStatus": "assessor_review_required",
            "rationale": "Drafted from the cited records",
            "citations": [{"kind": "catalogue", "ref": requirement}],
        }
        made = harness.tools.call(
            run.thread_id,
            "save_draft_finding",
            SaveDraftFindingInput.model_validate(draft),
            ProposalVerdict,
            step="reexecuted|save",
            segment=2,
        )
        changed = SaveDraftFindingInput.model_validate(
            {**draft, "rationale": "Drafted again from the records"}
        )
        again = harness.tools.call(
            run.thread_id, "save_draft_finding", changed, ProposalVerdict, step="reexecuted|save", segment=2
        )
        assert again.data == made.data  # the committed call's stored result
        saved = [
            c
            for c in world.core.calls
            if c.run_id == world.core.runs[run.thread_id].run_id
            and c.tool == "save_draft_finding"
            and c.success
            and c.key is not None
        ]
        assert len([c for c in saved if c.arguments.get("rationale", "").startswith("Drafted")]) == 1
        assert not any(c.arguments.get("rationale") == "Drafted again from the records" for c in saved)
    finally:
        harness.close()


def test_a_stopped_execution_makes_no_core_call() -> None:
    from psc_ai_orchestrator.core.client import CoreToolClient
    from psc_ai_orchestrator.tokens import TokenStore

    stop = threading.Event()
    stop.set()
    client = CoreToolClient(transport=None, tokens=TokenStore())  # type: ignore[arg-type]
    with pytest.raises(RunNotActiveError) as stopped:
        client.call_raw(str(uuid.uuid4()), "get_evidence", {}, step="s", segment=1, stop=stop)
    assert stopped.value.code == "STOPPED"


def test_the_memory_saver_fences_old_segments() -> None:
    saver = MemoryCheckpointSaver()
    thread = str(uuid.uuid4())
    saver.register_thread(thread, str(uuid.uuid4()), "validation_gaps", "0.3.0", str(uuid.uuid4()), 1)
    checkpoint = {
        "v": 4,
        "id": str(uuid.uuid1()),
        "ts": "2026-12-18T00:00:00+00:00",
        "channel_values": {},
        "channel_versions": {},
        "versions_seen": {},
        "updated_channels": None,
    }

    def config(segment: int) -> dict[str, Any]:
        return {"configurable": {"thread_id": thread, "checkpoint_ns": "", "segment": segment}}

    saver.put(config(1), checkpoint, {"source": "loop", "step": 1}, {})  # type: ignore[arg-type]
    assert saver.stop_thread(thread, 1)
    with pytest.raises(CheckpointFencedError):
        saver.put(config(1), checkpoint, {"source": "loop", "step": 2}, {})  # type: ignore[arg-type]
    assert saver.close_thread(thread, 1) is False
    assert saver.advance_thread(thread, 2)
    assert saver.advance_thread(thread, 2) is False  # never sideways or backwards
    with pytest.raises(CheckpointFencedError):
        saver.put(config(1), checkpoint, {"source": "loop", "step": 3}, {})  # type: ignore[arg-type]
    saver.put(config(2), checkpoint, {"source": "loop", "step": 4}, {})  # type: ignore[arg-type]
    assert saver.stop_thread(thread, 1) is False  # a stop of an earlier segment leaves segment 2 alone
    assert saver.close_thread(thread, 2) is True


def test_an_old_execution_never_refreshes_a_later_segments_token(world: World) -> None:
    """R2 review M1: the segment is checked before any refresh, so an old execution never sends the
    next segment's token to Core, nor drops it."""
    from psc_ai_orchestrator.tokens import OboToken

    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        world.core.resume_run(run)
        # Segment 2's token is already inside the refresh margin.
        harness.tokens.put(run.thread_id, OboToken(world.core.mint(run, lifetime=60)))
        hold.set()
        handle = harness.manager.wait(run.thread_id)
        assert (handle.status, handle.last_code) == ("awaiting_resume", "SEGMENT_SUPERSEDED")
        own = [c for c in world.core.calls if c.run_id == world.core.runs[run.thread_id].run_id]
        assert not any(c.tool == "refresh_obo" for c in own)
        current = harness.tokens.get(run.thread_id)
        assert current is not None and current.claims.segment == 2
    finally:
        harness.model.hold = None
        harness.close()


def test_a_cancel_while_a_stop_is_pending_closes_the_thread(world: World) -> None:
    """R2 review M2: Core's cancel closes the thread whatever its segment or stopped flag; the old
    execution is fenced out at once and the run is retired when it returns."""
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        assert harness.manager.stop(run.thread_id, 1) is False
        harness.manager.cancel(run.thread_id)
        assert harness.saver.thread(run.thread_id).closed is True
        hold.set()
        handle = harness.manager.wait(run.thread_id)
        assert handle.status == "cancelled"
        assert harness.manager.active_runs() == 0
        assert harness.tokens.get(run.thread_id) is None
    finally:
        harness.model.hold = None
        harness.close()


def test_a_resume_with_the_same_segment_never_disturbs_the_running_execution(world: World) -> None:
    """R2 review L5: only a later segment may stop the current execution."""
    harness = Harness(world)
    try:
        run, hold = _start_held(harness, world)
        time.sleep(0.2)
        with pytest.raises(RunRefusedError) as refused:
            harness.manager.resume(run.thread_id, {}, world.core.mint(run))  # segment 1 again
        assert (refused.value.status, refused.value.code) == (409, "RUN_ACTIVE")
        execution = harness.manager.get(run.thread_id).execution
        assert execution is not None and not execution.stop.is_set()
        hold.set()
        harness.model.hold = None
        handle = harness.manager.wait(run.thread_id)
        assert handle.status in ("interrupted", "completed")
    finally:
        harness.model.hold = None
        harness.close()


def test_a_stop_of_a_queued_execution_cancels_it(world: World) -> None:
    """A stop of an execution that never started (the executor was busy) confirms at once."""
    from psc_ai_orchestrator.runtime.runs import RunManager

    harness = Harness(world)
    busy = threading.Event()
    single = RunManager(
        saver=harness.saver,
        checkpointer=harness.saver,
        tools=harness.tools,
        gateway=harness.gateway,
        tokens=harness.tokens,
        workers=1,
    )
    try:
        harness.model.hold = busy
        core = world.core
        first = core.create_run(world.a.version, "validation_gaps", world.a.manager)
        single.start(
            first.thread_id,
            "validation_gaps",
            "0.3.0",
            world.a.version.version_id,
            _evidence(world),
            core.mint(first),
        )
        second = core.create_run(world.b.version, "validation_gaps", world.b.manager)
        single.start(
            second.thread_id, "validation_gaps", "0.3.0", world.b.version.version_id, {}, core.mint(second)
        )
        time.sleep(0.2)
        assert single.stop(second.thread_id, 1) is True  # queued: cancelled, confirmed
        handle = single.get(second.thread_id)
        assert handle is not None and (handle.status, handle.last_code) == ("awaiting_resume", "STOPPED")
        assert harness.saver.thread(second.thread_id).stopped is True
    finally:
        busy.set()
        harness.model.hold = None
        single.shutdown()
        harness.close()


def test_a_token_with_an_unbounded_segment_is_refused(world: World) -> None:
    """R2 review L4: segments are bounded like the stop endpoint and checkpoint metadata."""
    from psc_ai_orchestrator.runtime.runs import MAX_SEGMENT, accept_token

    run = world.core.create_run(world.a.version, "validation_gaps", world.a.manager)
    run.segment = MAX_SEGMENT + 1
    with pytest.raises(RunRefusedError) as refused:
        accept_token(world.core.mint(run), run.thread_id, time.time())
    assert (refused.value.status, refused.value.code) == (400, "INVALID_TOKEN")
