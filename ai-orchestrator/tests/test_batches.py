"""A large standard in parts (run input ``requirementIds``), the calls kept for the end of a run, and the
judgement of every testing procedure."""

from __future__ import annotations

from collections.abc import Iterator
from typing import Any

import pytest
from support.harness import Harness
from support.world import World, build_world

from psc_ai_orchestrator.graphs import InputError, _scoping_input, _validation_input
from psc_ai_orchestrator.graphs.common import Limits
from psc_ai_orchestrator.runtime.config import LimitsConfig

RID = "SDS-1.3"


@pytest.fixture
def world() -> World:
    return build_world()


@pytest.fixture
def harness(world: World) -> Iterator[Harness]:
    h = Harness(world)
    yield h
    h.close()


def _evidence(world: World) -> str:
    version = world.a.version
    return ",".join(
        e.evidence_id for e in world.core.evidence.values() if e.assessment_id == version.assessment_id
    )


def _calls(world: World, run: Any, tool: str) -> list[Any]:
    return [c for c in world.core.calls if c.run_id == run.run_id and c.tool == tool and c.success]


def test_a_batch_judges_its_requirements_only_and_does_not_wait_for_people(
    world: World, harness: Harness
) -> None:
    wanted = ["SDS-1.5", RID]
    run, handle = harness.start(
        world.a, "validation_gaps", {"requirementIds": ",".join(wanted), "evidenceIds": _evidence(world)}
    )
    assert handle.status == "completed" and run.status == "completed"
    saved = [c.arguments["requirementId"] for c in _calls(world, run, "save_draft_finding")]
    assert sorted(saved) == sorted(wanted)


def test_the_batches_together_judge_what_one_run_would(world: World, harness: Harness) -> None:
    applies = [r for r, s in world.a.version.statuses.items() if s.applicability == "applicable"]
    saved: list[str] = []
    for i in range(0, len(applies), 2):
        run, handle = harness.start(
            world.a,
            "validation_gaps",
            {"requirementIds": ",".join(applies[i : i + 2]), "evidenceIds": _evidence(world)},
        )
        assert handle.status == "completed"
        saved += [c.arguments["requirementId"] for c in _calls(world, run, "save_draft_finding")]
    assert sorted(saved) == sorted(applies)


def test_a_scoping_batch_looks_at_its_requirements_only(world: World, harness: Harness) -> None:
    open_ = [r for r, s in world.a.version.statuses.items() if s.applicability == "undetermined"]
    for r in list(world.a.version.statuses)[:3]:
        world.a.version.statuses[r].applicability = "undetermined"
    wanted = next(iter(world.a.version.statuses))
    run, handle = harness.start(world.a, "scoping_applicability", {"requirementIds": wanted})
    assert handle.status == "completed"
    looked_at = {c.arguments["requirementId"] for c in _calls(world, run, "validate_compliance_rule")}
    assert looked_at == {wanted} and wanted not in open_


@pytest.mark.parametrize("given", ["", "a b", "SDS-1.1,SDS-1.1", ",".join(f"R-{i}" for i in range(101))])
def test_a_malformed_batch_is_refused(given: str) -> None:
    for read in (_validation_input, _scoping_input):
        with pytest.raises(InputError):
            read({"requirementIds": given})


def test_a_run_at_cores_call_limit_can_still_say_so(world: World) -> None:
    harness = Harness(world, limits=Limits(max_tool_calls=100_000))
    try:
        core = world.core
        begin = core.create_run

        def nearly_used(*args: Any, **kwargs: Any) -> Any:
            run = begin(*args, **kwargs)
            run.calls = 470
            return run

        core.create_run = nearly_used  # type: ignore[method-assign]
        run, handle = harness.start(world.a, "validation_gaps", {"evidenceIds": _evidence(world)})
        assert handle.last_code == "CORE_QUOTA"
        assert run.status == "interrupted"  # Core heard it from the run itself
    finally:
        harness.close()


def test_every_testing_procedure_reaches_the_model_and_core(world: World, harness: Harness) -> None:
    run, _ = harness.start(
        world.a, "validation_gaps", {"requirementIds": RID, "evidenceIds": _evidence(world)}
    )
    (saved,) = _calls(world, run, "save_draft_finding")
    assert saved.arguments["proposedStatus"] == "satisfied"
    (judged,) = saved.arguments["procedures"]
    assert judged["procedureId"] == f"{RID}.a" and judged["result"] == "met" and judged["evidenceIds"]


def _judged(result: str = "met", procedure: str = f"{RID}.a", evidence: bool = True) -> dict[str, Any]:
    return {"procedureId": procedure, "result": result, "evidence": evidence, "reason": "As shown."}


@pytest.mark.parametrize(
    ("status", "judged"),
    [
        ("satisfied", []),
        ("satisfied", [_judged(procedure=f"{RID}.z")]),
        ("satisfied", [_judged(), _judged()]),
        ("satisfied", [_judged(), _judged(procedure=f"{RID}.z")]),
        ("satisfied", [_judged(evidence=False)]),
        ("satisfied", [_judged("not_shown")]),
        ("satisfied", [_judged("not_met")]),
        ("not_satisfied", [_judged("met")]),
        ("not_satisfied", [_judged("not_shown")]),
    ],
)
def test_nothing_is_concluded_while_a_procedure_is_open(
    world: World, status: str, judged: list[dict[str, Any]]
) -> None:
    own = sorted(world.core._own_evidence(world.a.version, RID))[:1]
    script = {
        "draft_finding": {
            "proposedStatus": status,
            "procedures": [
                {
                    "procedureId": j["procedureId"],
                    "result": j["result"],
                    "evidenceIds": own if j["evidence"] else [],
                    "reason": j["reason"],
                }
                for j in judged
            ],
        }
    }
    harness = Harness(world, script=script)
    try:
        run, handle = harness.start(
            world.a, "validation_gaps", {"requirementIds": RID, "evidenceIds": ",".join(own)}
        )
        assert handle.status == "completed"
        (saved,) = _calls(world, run, "save_draft_finding")
        assert saved.arguments["proposedStatus"] == "insufficient_evidence"
        assert _calls(world, run, "request_human_review")
    finally:
        harness.close()


def test_what_a_document_says_of_an_interview_does_not_carry_it_out(
    world: World, harness: Harness, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(
        world.core,
        "procedures",
        lambda rid: [{"procedureId": f"{rid}.a", "procedureTypes": ["interview", "observation"]}],
    )
    run, _ = harness.start(
        world.a, "validation_gaps", {"requirementIds": RID, "evidenceIds": _evidence(world)}
    )
    (saved,) = _calls(world, run, "save_draft_finding")
    assert saved.arguments["proposedStatus"] == "insufficient_evidence"
    assert [p["result"] for p in saved.arguments["procedures"]] == ["not_shown"]
    assert _calls(world, run, "request_human_review")


def test_evidence_a_procedure_rests_on_is_cited(world: World, harness: Harness) -> None:
    run, _ = harness.start(
        world.a, "validation_gaps", {"requirementIds": RID, "evidenceIds": _evidence(world)}
    )
    (saved,) = _calls(world, run, "save_draft_finding")
    cited = {c["ref"] for c in saved.arguments["citations"] if c["kind"] == "evidence"}
    assert {e for p in saved.arguments["procedures"] for e in p["evidenceIds"]} <= cited


def test_the_service_stops_before_the_calls_core_keeps() -> None:
    assert LimitsConfig().max_tool_calls == 490 == Limits().max_tool_calls
