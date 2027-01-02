"""Planning & Collection graph (HLD §4.2, FR-EVID-02, FR-TEST-01), version 0.1.0.

plan -> remarks (one requirement that may apply per step, looping) -> finish.

The platform plans evidence and tests from the pack by fixed rules. The model adds remarks: which components
the evidence can come from, and which tests it would do. A remark changes no plan, asks nobody for anything
and starts no test. What the model leaves out stays planned.
"""

from __future__ import annotations

from typing import Any

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    ApplicableRequirements,
    CompleteRunInput,
    CreateSecurityTestPlanInput,
    EvidenceRemark,
    GetApplicableRequirementsInput,
    GetPlanningBasisInput,
    Page,
    PlanningBasis,
    ProposeEvidenceRequirementsInput,
    RunCompleted,
    SuggestionSaved,
    TestRemark,
)
from psc_ai_orchestrator.gateway.schemas import PlanningNotes
from psc_ai_orchestrator.gateway.types import ENDS_RUN, Data, GatewayError, Instruction
from psc_ai_orchestrator.graphs.common import (
    MAX_REQUIREMENTS,
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
    stop_on_run_refusal,
)
from psc_ai_orchestrator.graphs.reading import read_requirement
from psc_ai_orchestrator.guard import text as text_guard

NAME = "planning_collection"
VERSION = "0.1.0"

# As in the plan of tests: what is undecided stays needed until a person decides.
_NEEDS_NOTHING = "not_applicable"
MAX_PAGES = 1000


def plan(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    wanted = state.get("inputRequirements")
    batch: list[str] = []
    total = 0
    pack = "none"
    cursor: str | None = None
    for page_no in range(MAX_PAGES):
        page = ctx.tools.call(
            ctx.thread_id,
            "get_applicable_requirements",
            GetApplicableRequirementsInput(page=Page(limit=100, cursor=cursor)),
            ApplicableRequirements,
            step=f"plan|{ctx.segment}|{page_no}|{cursor or ''}",
            log=ctx.log,
        ).data
        for item in page.items:
            total += 1
            pack = item.packId
            if item.applicability != _NEEDS_NOTHING and (wanted is None or item.requirementId in wanted):
                batch.append(item.requirementId)
        cursor = page.nextCursor
        if cursor is None:
            break
    if cursor is not None or len(batch) > MAX_REQUIREMENTS:
        raise RunStoppedError("failed", "TOO_MANY_REQUIREMENTS")
    return dict(
        check_state(
            {
                "threadId": ctx.thread_id,
                "assessmentVersionId": ctx.assessment_version_id,
                "graphVersion": ctx.graph_version,
                "packId": pack,
                "cursor": {"phase": "plan", "requirementBatch": batch, "position": 0},
                "totals": {"enumerated": total, "inScope": len(batch)},
                "proposals": [],
                "unescalated": [],
                "counters": counters(state, ctx),
                "lastError": None,
            }
        )
    )


def checked(
    notes: PlanningNotes, basis: PlanningBasis
) -> tuple[list[EvidenceRemark], list[TestRemark], str | None]:
    """The remarks about things that exist, each once, and why any was dropped. Core checks again."""
    why: str | None = None
    kinds = {e.definitionId: frozenset(e.targetComponentTypes) for e in basis.evidence}
    types = {c.name: c.type for c in basis.components}
    evidence: dict[str, EvidenceRemark] = {}
    for e in notes.evidence:
        fits = kinds.get(e.definitionId)
        if fits is None or any(c not in types or (fits and types[c] not in fits) for c in e.components):
            why = "NOT_IN_THE_PLAN"
        elif text_guard.problem(e.reason) is not None:
            why = "TEXT_REFUSED"
        else:
            named = list(dict.fromkeys(e.components))
            evidence.setdefault(e.definitionId, e.model_copy(update={"components": named}))
    known = {t.testId for t in basis.tests}
    tests: dict[str, TestRemark] = {}
    for t in notes.tests:
        if t.testId not in known:
            why = "NOT_IN_THE_PLAN"
        elif text_guard.problem(t.reason) is not None:
            why = "TEXT_REFUSED"
        else:
            tests.setdefault(t.testId, t)
    return list(evidence.values()), list(tests.values()), why


def _ask(
    ctx: RunContext, pack: str, requirement_id: str, basis: Data, step: str
) -> tuple[PlanningNotes | None, str | None]:
    requirement = read_requirement(ctx, pack, requirement_id, step)
    shown = requirement.model_dump(
        mode="json", include={"requirementId", "shortTitle", "text", "testingProcedures"}
    )
    shown["evidence"] = [
        {"definitionId": d.definitionId, "title": d.title} for d in requirement.evidenceDefinitions
    ]
    try:
        answer = ctx.ask(
            "planning",
            [Instruction("planning_task"), Data("requirement", "platform", shown), basis],
            PlanningNotes,
            step=step,
            requirement_id=requirement_id,
        )
    except GatewayError as e:
        if e.code in ENDS_RUN:
            raise RunStoppedError("failed", e.code) from None
        return None, e.code
    ctx.forward_model_requests(answer.output.toolRequests, step, requirement_id, frozenset({requirement_id}))
    return (None, "DLP_REFUSED") if answer.withheld_units else (answer.output, None)


def remarks(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    cursor = dict(state.get("cursor") or {})
    position = int(state.get("cursor", {}).get("position", 0))
    requirement_id = state.get("cursor", {}).get("requirementBatch", [])[position]
    proposals = list(state.get("proposals") or [])
    unescalated = list(state.get("unescalated") or [])
    totals = dict(state.get("totals") or {})
    step = f"planning|{requirement_id}|{ctx.segment}"
    why: str | None = None
    try:
        basis = ctx.tools.call(
            ctx.thread_id,
            "get_planning_basis",
            GetPlanningBasisInput(requirementId=requirement_id),
            PlanningBasis,
            step=f"{step}|basis",
            log=ctx.log,
        )
        evidence: list[EvidenceRemark] = []
        tests: list[TestRemark] = []
        if basis.data.tests or any(e.state != "received" for e in basis.data.evidence):
            shown = Data("plan", basis.trust, basis.data.model_dump(mode="json"))
            notes, why = _ask(ctx, state.get("packId", "none"), requirement_id, shown, step)
            if notes is not None:
                evidence, tests, why = checked(notes, basis.data)
        if tests:
            ctx.tools.call(
                ctx.thread_id,
                "create_security_test_plan",
                CreateSecurityTestPlanInput(requirementId=requirement_id, tests=tests),
                SuggestionSaved,
                step=f"{step}|tests",
                log=ctx.log,
            )
            totals["tests"] = totals.get("tests", 0) + len(tests)
        # Last, and also without a remark: it says that the requirement was looked at. After a dropped
        # remark it is looked at once more by another run.
        if evidence or why is None:
            ctx.tools.call(
                ctx.thread_id,
                "propose_evidence_requirements",
                ProposeEvidenceRequirementsInput(requirementId=requirement_id, items=evidence),
                SuggestionSaved,
                step=f"{step}|evidence",
                log=ctx.log,
            )
        if why is None:
            proposals.append(requirement_id)
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        why = e.code
    if why is not None:
        unescalated.append(requirement_id)
    cursor["position"] = position + 1
    return dict(
        check_state(
            {
                "cursor": cursor,
                "proposals": proposals,
                "unescalated": unescalated,
                "totals": totals,
                "counters": counters(state, ctx),
                "lastError": {"code": why, "at": requirement_id} if why is not None else None,
            }
        )
    )


def finish(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    t = state.get("totals") or {}
    left = list(dict.fromkeys(state.get("unescalated") or []))
    ctx.tools.call(
        ctx.thread_id,
        "complete_run",
        CompleteRunInput(
            outcome="completed",
            summary=f"{len(state.get('proposals') or [])} of {t.get('inScope', 0)} requirements that may "
            f"apply looked at; {t.get('tests', 0)} tests suggested. The plan itself is unchanged.",
            unreviewedRequirements=left or None,
        ),
        RunCompleted,
        step=f"complete|completed|{ctx.segment}",
        log=ctx.log,
    )
    return dict(check_state({"outcome": "completed", "counters": counters(state, ctx)}))


def _next(state: GraphState) -> str:
    cursor = state.get("cursor") or {}
    if int(cursor.get("position", 0)) < len(cursor.get("requirementBatch", [])):
        return "remarks"
    return "finish"


def build() -> StateGraph[GraphState, RunContext, GraphState, GraphState]:
    graph = StateGraph(GraphState, context_schema=RunContext)
    graph.add_node("plan", plan)
    graph.add_node("remarks", remarks)
    graph.add_node("finish", finish)
    graph.add_edge(START, "plan")
    graph.add_conditional_edges("plan", _next, ["remarks", "finish"])
    graph.add_conditional_edges("remarks", _next, ["remarks", "finish"])
    graph.add_edge("finish", END)
    return graph
