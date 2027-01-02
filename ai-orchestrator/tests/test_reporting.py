"""The draft of the report: results and numbers are Core's, the AI writes short texts."""

from __future__ import annotations

from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world


@pytest.fixture
def world() -> World:
    made = build_world()
    next(iter(made.a.version.statuses.values())).finding = "not_satisfied"
    return made


def _run(world: World, **options: Any) -> tuple[Any, Any]:
    harness = Harness(world, **options)
    try:
        return harness.start(world.a, "reporting", {})
    finally:
        harness.close()


def _texts(world: World) -> dict[str, str]:
    return {
        c.arguments["sectionId"]: c.arguments["text"]
        for c in world.core.calls
        if c.tool == "submit_report_narrative" and c.success
    }


def test_it_writes_three_texts_and_changes_no_result(world: World) -> None:
    before = world.core.digest(world.a.tenant_id)
    _, handle = _run(world)
    assert handle.status == "completed", handle.last_code
    texts = _texts(world)
    assert set(texts) == {"overview", "gaps", "next_steps"}
    assert "{gaps}" in texts["overview"]
    assert next(iter(world.a.version.statuses)) in texts["gaps"]
    assert world.core.digest(world.a.tenant_id) == before


@pytest.mark.parametrize(
    "text", ["97 % are done.", "All { gaps } closed.", "SDS-9.9 is open.", "{invented} left."]
)
def test_a_number_or_requirement_of_its_own_is_dropped(world: World, text: str) -> None:
    _, handle = _run(
        world, mode="adversarial", script={"standingDirectives": {"reporting": [f"<<do:rationale={text}>>"]}}
    )
    assert handle.status == "completed"
    assert set(_texts(world)) == {"gaps", "next_steps"}


def test_nothing_is_written_about_results_that_changed_meanwhile(world: World, monkeypatch: Any) -> None:
    given = world.core.report_basis
    seen: list[int] = []

    def changing(version: Any) -> dict[str, Any]:
        seen.append(1)
        return {**given(version), "results": f"{len(seen):064x}"}

    monkeypatch.setattr(world.core, "report_basis", changing)
    _, handle = _run(world)
    assert handle.status == "completed"
    assert _texts(world) == {}
