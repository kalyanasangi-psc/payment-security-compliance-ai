"""Increment 1.5d: a cancel of an unknown thread is a remembered no-op, so a start that arrives after
its own cancel is refused with 409 RUN_CANCELLED and never runs (INTERNAL_TOOL_CONTRACTS.md §5)."""

from __future__ import annotations

import time
import uuid
from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world

from psc_ai_orchestrator.runtime import runs
from psc_ai_orchestrator.runtime.runs import CancelledThread, RunManager, RunRefusedError


@pytest.fixture
def world() -> World:
    return build_world()


class Clock:
    def __init__(self, now: float) -> None:
        self.now = now

    def __call__(self) -> float:
        return self.now


def _manager(harness: Harness, clock: Clock) -> RunManager:
    return RunManager(
        saver=harness.saver,
        checkpointer=harness.saver,
        tools=harness.tools,
        gateway=harness.gateway,
        tokens=harness.tokens,
        clock=clock,
    )


def _start_args(world: World) -> tuple[Any, tuple[str, str, str, str, dict[str, str], str]]:
    run = world.core.create_run(world.a.version, "validation_gaps", world.a.manager, None)
    token = world.core.mint(run)
    return run, (
        run.thread_id,
        "validation_gaps",
        "0.3.0",
        world.a.version.version_id,
        _evidence(world),
        token,
    )


def _evidence(world: World) -> dict[str, str]:
    found = [
        e.evidence_id
        for e in world.core.evidence.values()
        if e.assessment_id == world.a.version.assessment_id
    ]
    return {"evidenceIds": ",".join(found)}


def test_a_start_after_its_own_cancel_is_refused_and_the_graph_never_starts(world: World) -> None:
    harness = Harness(world)
    try:
        run, args = _start_args(world)
        answer = harness.manager.cancel(run.thread_id)
        assert answer == CancelledThread(run.thread_id, "cancelled")
        with pytest.raises(RunRefusedError) as refused:
            harness.manager.start(*args)
        assert (refused.value.status, refused.value.code) == (409, "RUN_CANCELLED")
        # Nothing ran: no handle, no registered thread, no token kept, no tool call reached Core.
        assert harness.manager.get(run.thread_id) is None
        assert harness.saver.thread(run.thread_id) is None
        assert harness.tokens.get(run.thread_id) is None
        assert not [c for c in world.core.calls if c.run_id == run.run_id]
        # A repeated cancel is still a no-op success.
        assert harness.manager.cancel(run.thread_id).status == "cancelled"
    finally:
        harness.close()


def test_a_cancel_of_an_unknown_thread_drops_a_token_held_for_it(world: World) -> None:
    harness = Harness(world)
    try:
        run, args = _start_args(world)
        harness.tokens.put(run.thread_id, runs.OboToken(args[5]))
        harness.manager.cancel(run.thread_id)
        assert harness.tokens.get(run.thread_id) is None
    finally:
        harness.close()


def test_a_cancel_closes_a_thread_of_an_earlier_graph_version(world: World) -> None:
    harness = Harness(world)
    try:
        run = world.core.create_run(world.a.version, "scoping_applicability", world.a.manager, None)
        harness.saver.register_thread(
            run.thread_id, world.a.tenant_id, "scoping_applicability", "0.3.0", world.a.version.version_id
        )
        assert harness.manager.cancel(run.thread_id).status == "cancelled"
        info = harness.saver.thread(run.thread_id)
        assert info is not None and info.closed
        assert harness.manager.cancel(run.thread_id).status == "cancelled"  # again: no-op
    finally:
        harness.close()


def test_tombstones_lapse_after_the_token_lifetime(world: World) -> None:
    harness = Harness(world)
    clock = Clock(time.time() - runs.TOMBSTONE_SECONDS - 1)
    manager = _manager(harness, clock)
    try:
        run, args = _start_args(world)
        manager.cancel(run.thread_id)
        assert manager.tombstones() == 1
        clock.now = time.time()  # the tombstone has lapsed; the fresh token is valid now
        manager.start(*args)
        assert manager.wait(run.thread_id).status in ("interrupted", "completed")
        assert manager.tombstones() == 0
    finally:
        manager.shutdown()
        harness.close()


def test_a_tombstone_still_refuses_a_start_just_before_it_lapses(world: World) -> None:
    harness = Harness(world)
    clock = Clock(time.time() - runs.TOMBSTONE_SECONDS + 5)
    manager = _manager(harness, clock)
    try:
        run, args = _start_args(world)
        manager.cancel(run.thread_id)
        clock.now = time.time()
        with pytest.raises(RunRefusedError) as refused:
            manager.start(*args)
        assert refused.value.code == "RUN_CANCELLED"
    finally:
        manager.shutdown()
        harness.close()


def test_tombstones_are_capped_and_the_oldest_is_dropped_first(world: World) -> None:
    harness = Harness(world)
    try:
        oldest, args = _start_args(world)
        harness.manager.cancel(oldest.thread_id)
        newest = None
        for _ in range(runs.MAX_TOMBSTONES):
            newest = str(uuid.uuid4())
            harness.manager.cancel(newest)
        assert harness.manager.tombstones() == runs.MAX_TOMBSTONES
        # The oldest was dropped: its start now goes through; the newest is still remembered.
        harness.manager.start(*args)
        assert harness.manager.wait(oldest.thread_id).status in ("interrupted", "completed")
        assert newest is not None
        assert harness.manager._tombstoned(newest)  # noqa: SLF001 - checks the bound directly
    finally:
        harness.close()


def test_a_cancel_after_a_start_still_stops_the_run_without_a_tombstone(world: World) -> None:
    harness = Harness(world)
    try:
        run, _ = harness.start(world.a, "validation_gaps", _evidence(world))
        assert harness.manager.cancel(run.thread_id).thread_id == run.thread_id
        assert harness.manager.tombstones() == 0
    finally:
        harness.close()
