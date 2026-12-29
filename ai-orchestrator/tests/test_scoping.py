"""Scope and applicability: the pack's rules decide on confirmed facts, the model only explains."""

from __future__ import annotations

import json
from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world

from psc_ai_orchestrator.graphs.scoping import result_of

STORES = "environment.stores_demo_data"
COMPONENT = "component.stores_demo_data"


@pytest.fixture
def world() -> World:
    made = build_world()
    made.a.version.facts.clear()
    made.a.version.messages.clear()
    for status in made.a.version.statuses.values():
        status.applicability = "undetermined"
    return made


def _run(world: World, **options: Any) -> Harness:
    harness = Harness(world, **options)
    try:
        _, handle = harness.start(world.a, "scoping_applicability")
        assert handle.status == "completed", handle.last_code
    finally:
        harness.close()
    return harness


def _applicability(world: World) -> set[str]:
    return {s.applicability for s in world.a.version.statuses.values()}


def _calls(world: World, tool: str) -> list[Any]:
    return [c for c in world.core.calls if c.tool == tool]


@pytest.mark.parametrize(
    ("results", "expected"),
    [
        ([], None),
        (["applicable", "applicable"], "applicable"),
        (["conditionally_applicable"], "conditionally_applicable"),
        (["investigate"], "not_applicable"),
        (["not_applicable", "investigate"], "not_applicable"),
        (["applicable", "investigate"], None),
        (["applicable", "not_evaluable"], None),
        (["investigate", "not_evaluable"], None),
        (["applicable", "conditionally_applicable"], None),
        (["something_new"], None),
    ],
)
def test_what_the_rules_say_together(results: list[str], expected: str | None) -> None:
    assert result_of(results) == expected


def test_without_confirmed_facts_everything_stays_undetermined(world: World) -> None:
    harness = _run(world)
    assert harness.payloads == []  # nothing to explain
    assert _applicability(world) == {"undetermined"}
    assert not _calls(world, "propose_applicability")
    assert sorted(_calls(world, "complete_run")[-1].arguments["unreviewedRequirements"]) == sorted(
        world.a.version.statuses
    )


def test_a_note_nobody_confirmed_decides_nothing(world: World) -> None:
    message = world.core.say(world.a.version, "Stores demo data: yes")
    harness = Harness(world)
    try:
        harness.start(world.a, "discovery")
    finally:
        harness.close()
    assert [f.ref for f in world.a.version.facts] == [message]
    _run(world)
    assert _applicability(world) == {"undetermined"}


def test_a_confirmed_yes_makes_the_requirements_applicable(world: World) -> None:
    world.core.declare(world.a.version, STORES, True)
    _run(world)
    assert _applicability(world) == {"applicable"}
    assert "unreviewedRequirements" not in _calls(world, "complete_run")[-1].arguments


def test_a_confirmed_no_waits_for_approval(world: World) -> None:
    world.core.declare(world.a.version, STORES, False)
    before = len(world.core.reviews)
    _run(world)
    assert _applicability(world) == {"not_applicable_pending_approval"}
    kinds = {r.kind for r in world.core.reviews[before:]}
    assert kinds == {"not_applicable_approval"}


def test_components_with_an_answer_are_proposed_and_the_others_left(world: World) -> None:
    version = world.a.version
    world.core.declare(version, COMPONENT, True, "Card vault")
    world.core.declare(version, COMPONENT, False, "Print server")
    world.core.declare(version, COMPONENT, None, "Old laptop")
    _run(world)
    assert {k: (v.decision, v.approval_state) for k, v in version.scope.items()} == {
        "Card vault": ("in", "not_required"),
        "Print server": ("out", "pending"),
    }
    assert "1 without a result" in _calls(world, "complete_run")[-1].arguments["summary"]
    proposed = len(_calls(world, "propose_scope_decision"))
    _run(world)  # decided ones are not proposed again
    assert len(_calls(world, "propose_scope_decision")) == proposed


@pytest.mark.parametrize(
    "answer",
    [
        {"justification": "The answers contradict each other.", "doubtful": True},
        {"justification": "See https://example.test/x"},
        {"justification": "The platform is certified."},
        {"other": 1},
    ],
)
def test_without_a_usable_explanation_a_person_decides(world: World, answer: dict[str, Any]) -> None:
    world.core.declare(world.a.version, STORES, True)
    world.core.declare(world.a.version, COMPONENT, True, "Card vault")
    _run(world, script={"justification": answer})
    assert _applicability(world) == {"undetermined"} and not world.a.version.scope
    assert len(_calls(world, "complete_run")[-1].arguments["unreviewedRequirements"]) == 6


def test_component_names_stay_out_of_checkpoints_and_step_names(world: World) -> None:
    world.core.declare(world.a.version, COMPONENT, True, "Zebra vault")
    harness = _run(world)
    (run,) = world.core.runs.values()
    config = {"configurable": {"thread_id": run.thread_id, "checkpoint_ns": ""}}
    saved = "".join(str(t.checkpoint) + str(t.pending_writes) for t in harness.saver.list(config))
    assert run.thread_id in saved and "Zebra" not in saved
    assert "Zebra" not in json.dumps([repr(r) for r in harness.trace.records()])


def test_what_a_person_decided_is_left_alone(world: World) -> None:
    status = world.a.version.statuses["SDS-1.1"]
    status.applicability, status.set_by, status.accepted = "undetermined", "person", True
    world.core.declare(world.a.version, STORES, True)
    _run(world)
    assert status.applicability == "undetermined"
    assert _calls(world, "complete_run")[-1].arguments["unreviewedRequirements"] == ["SDS-1.1"]
