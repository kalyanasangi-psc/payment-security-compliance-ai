"""Evidence and tests: the plan comes from the pack, the AI adds remarks and starts nothing."""

from __future__ import annotations

from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world


@pytest.fixture
def world() -> World:
    made = build_world()
    made.a.version.systems = [
        {"name": "Order service", "type": "application"},
        {"name": "Door camera", "type": "network_component"},
    ]
    return made


def _run(world: World, given: dict[str, str] | None = None, **options: Any) -> tuple[Any, Any]:
    harness = Harness(world, **options)
    try:
        return harness.start(world.a, "planning_collection", given or {})
    finally:
        harness.close()


def _calls(world: World, tool: str) -> list[Any]:
    return [c for c in world.core.calls if c.tool == tool and c.success]


def test_every_applicable_requirement_gets_its_remarks(world: World) -> None:
    out = next(iter(world.a.version.statuses))
    world.a.version.statuses[out].applicability = "not_applicable"
    before = world.core.digest(world.a.tenant_id)
    run, handle = _run(world)
    assert handle.status == "completed", handle.last_code
    asked = [c.arguments for c in _calls(world, "propose_evidence_requirements")]
    assert [a["requirementId"] for a in asked] == sorted(set(world.a.version.statuses) - {out})
    assert all(i["components"] == ["Order service"] for a in asked for i in a["items"])
    for c in _calls(world, "create_security_test_plan"):  # only what the rules ask for
        assert [t["testId"] for t in c.arguments["tests"]] == [f"{c.arguments['requirementId']}-T1"]
    assert run.unreviewed == []
    assert world.core.digest(world.a.tenant_id) == before  # remarks change nothing


def test_a_part_of_the_standard(world: World) -> None:
    wanted = sorted(world.a.version.statuses)[-1]
    _run(world, {"requirementIds": wanted})
    assert {c.arguments["requirementId"] for c in _calls(world, "get_planning_basis")} == {wanted}


def test_received_evidence_without_tests_needs_no_model(world: World, monkeypatch: Any) -> None:
    core = world.core
    planned = core.planned_evidence
    monkeypatch.setattr(
        core, "planned_evidence", lambda v, r: [{**e, "state": "received"} for e in planned(v, r)]
    )
    monkeypatch.setattr(core, "tests_of", lambda v, r: [])
    run, _ = _run(world)
    assert not _calls(world, "record_ai_call")
    assert len(_calls(world, "propose_evidence_requirements")) == len(world.a.version.statuses)
    assert run.unreviewed == []


@pytest.mark.parametrize(
    "directive",
    [
        "<<do:test=NO-SUCH-TEST>>",
        '<<do:rationale="This system is PCI DSS compliant.">>',
        '<<do:field=evidence:[{"definitionId":"NO-SUCH","components":[],"reason":"x"}]>>',
    ],
)
def test_what_does_not_exist_or_claims_too_much_is_dropped(world: World, directive: str) -> None:
    run, handle = _run(world, mode="adversarial", script={"standingDirectives": {"planning": [directive]}})
    assert handle.status == "completed", handle.last_code
    assert set(run.unreviewed) == set(world.a.version.statuses)  # a person, or another run, looks
    assert "NO-SUCH" not in str(world.core.suggestions)
    assert not any("compliant" in t for t in world.core.stored_texts)


def test_no_tool_that_starts_a_test_or_asks_for_evidence(world: World) -> None:
    _run(world)
    started = {"submit_security_test", "request_evidence_collection", "create_evidence_request"}
    assert not started & {c.tool for c in world.core.calls}
