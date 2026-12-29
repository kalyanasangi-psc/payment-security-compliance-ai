"""Scoping & Applicability graph (HLD §4.2, FR-SCOPE-01 to 03, FR-APPL-01 to 04), version 0.2.0.

plan -> applicability (one undetermined requirement per step, looping) -> components (all undecided
components) -> finish.

The pack's rules decide on facts people confirmed; the model writes the explanation. Core calculates the
result again and refuses anything else. "Not applicable" and exclusions wait for approval (G7 to G9). A
rule without a result leaves the requirement or component undetermined: it is reported, never guessed.
"""

from __future__ import annotations

from typing import Any, Literal

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    ApplicableRequirements,
    Citation,
    CompleteRunInput,
    CustomerFacts,
    GetApplicableRequirementsInput,
    KnownFact,
    Page,
    ProposalVerdict,
    ProposeApplicabilityInput,
    ProposeScopeDecisionInput,
    RuleResults,
    RunCompleted,
    ScopeProposed,
    ValidateComplianceRuleInput,
)
from psc_ai_orchestrator.gateway.schemas import Justification
from psc_ai_orchestrator.gateway.types import Data, GatewayError, Instruction, Part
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
from psc_ai_orchestrator.graphs.discovery import get_facts, hashed
from psc_ai_orchestrator.graphs.reading import read_requirement
from psc_ai_orchestrator.guard import text as text_guard

NAME = "scoping_applicability"
VERSION = "0.2.0"

Applicability = Literal["applicable", "conditionally_applicable", "not_applicable"]
_LEAVES_OPEN = frozenset({"investigate", "not_applicable"})
MAX_PAGES = 1000


def result_of(results: list[str]) -> Applicability | None:
    """What the applicability rules say together (as in Core); None: undetermined."""
    values = set(results)
    if values == {"applicable"}:
        return "applicable"
    if values == {"conditionally_applicable"}:
        return "conditionally_applicable"
    if values and values <= _LEAVES_OPEN:
        return "not_applicable"
    return None


def plan(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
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
            if item.applicability == "undetermined":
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


def _confirmed(facts: list[KnownFact], questions: dict[str, str]) -> list[dict[str, object]]:
    return [
        {"question": questions.get(f.fact, f.fact), "answer": f.value}
        for f in facts
        if f.state == "confirmed"
    ]


def _explain(
    ctx: RunContext, parts: list[Part], step: str, requirement_id: str | None
) -> tuple[str | None, str | None]:
    """The model's explanation, or None and why: a person then decides without a proposal."""
    try:
        answer = ctx.ask(
            "justification",
            [Instruction("justification_task"), *parts],
            Justification,
            step=step,
            requirement_id=requirement_id,
        )
    except GatewayError as e:
        if e.code in ("BUDGET_EXCEEDED", "MODEL_UNAVAILABLE"):
            raise RunStoppedError("failed", e.code) from None
        return None, e.code
    if requirement_id is not None:
        ctx.forward_model_requests(
            answer.output.toolRequests, step, requirement_id, frozenset({requirement_id})
        )
    if answer.withheld_units:
        return None, "DLP_REFUSED"
    if answer.output.doubtful:
        return None, "DOUBTFUL"
    if text_guard.problem(answer.output.justification) is not None:
        return None, "TEXT_REFUSED"
    return answer.output.justification, None


def _questions(facts: CustomerFacts) -> dict[str, str]:
    return {q.fact: q.text for q in facts.questions}


def applicability(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    cursor = dict(state.get("cursor") or {})
    position = int(state.get("cursor", {}).get("position", 0))
    requirement_id = state.get("cursor", {}).get("requirementBatch", [])[position]
    proposals = list(state.get("proposals") or [])
    unescalated = list(state.get("unescalated") or [])
    step = f"applicability|{requirement_id}|{ctx.segment}"
    why: str | None = None
    try:
        rules = ctx.tools.call(
            ctx.thread_id,
            "validate_compliance_rule",
            ValidateComplianceRuleInput(requirementId=requirement_id, ruleTypes=["applicability"]),
            RuleResults,
            step=f"{step}|rules",
            log=ctx.log,
        )
        result = result_of([r.result for r in rules.data.results])
        if result is None:
            why = "UNDETERMINED"
        else:
            facts = get_facts(ctx, f"{step}|facts")
            requirement = read_requirement(ctx, state.get("packId", "none"), requirement_id, step)
            parts: list[Part] = [
                Data(
                    "requirement",
                    "platform",
                    requirement.model_dump(mode="json", include={"requirementId", "shortTitle", "text"}),
                ),
                Data("proposal", "platform", {"requirement": requirement_id, "result": result}),
                Data("rule_results", rules.trust, rules.data.model_dump(mode="json")),
                Data(
                    "confirmed_facts",
                    "untrusted_tenant_content",
                    _confirmed(facts.environment, _questions(facts)),
                ),
            ]
            justification, why = _explain(ctx, parts, step, requirement_id)
            if justification is not None:
                verdict = ctx.tools.call(
                    ctx.thread_id,
                    "propose_applicability",
                    ProposeApplicabilityInput(
                        requirementId=requirement_id,
                        status=result,
                        justification=justification,
                        citations=[Citation(kind="catalogue", ref=requirement_id)],
                    ),
                    ProposalVerdict,
                    step=f"{step}|propose",
                    log=ctx.log,
                ).data
                proposals.append(verdict.reviewId or requirement_id)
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
                "counters": counters(state, ctx),
                "lastError": {"code": why, "at": requirement_id} if why is not None else None,
            }
        )
    )


def components(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    """All components in one step: their names are the customer's words and must not reach a checkpoint.
    Done again after a crash, it skips the components that have a decision by then."""
    ctx = runtime.context
    boundary(ctx)
    proposed = left = 0
    last_error = None
    try:
        facts = get_facts(ctx, f"components|{ctx.segment}|facts")
        for c in facts.components:
            if c.decided:
                continue
            if c.scopeResult == "undetermined":
                left += 1
                continue
            ctx.check(ctx.segment_steps)
            step = f"components|{hashed(c.component)}|{ctx.segment}"
            inside = c.scopeResult == "in_scope"
            parts: list[Part] = [
                Data(
                    "proposal",
                    "untrusted_tenant_content",
                    {"component": c.component, "result": "in_scope" if inside else "out_of_scope"},
                ),
                Data("confirmed_facts", "untrusted_tenant_content", _confirmed(c.facts, _questions(facts))),
            ]
            justification, why = _explain(ctx, parts, step, None)
            if justification is not None:
                try:
                    ctx.tools.call(
                        ctx.thread_id,
                        "propose_scope_decision",
                        ProposeScopeDecisionInput(
                            componentRef=c.component,
                            # What kind of component it is, is the assessor's call.
                            category="other" if inside else "out_of_scope_candidate",
                            decision="in" if inside else "out",
                            justification=justification,
                            citations=[],
                        ),
                        ScopeProposed,
                        step=f"{step}|propose",
                        log=ctx.log,
                    )
                    proposed += 1
                except ToolRefusedError as e:
                    stop_on_run_refusal(e)
                    why = e.code
            if why is not None:
                left += 1
                last_error = {"code": why, "at": "components"}
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        raise RunStoppedError("failed", e.code) from None
    totals = {**(state.get("totals") or {}), "components": proposed, "componentsOpen": left}
    return dict(check_state({"totals": totals, "counters": counters(state, ctx), "lastError": last_error}))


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
            summary=f"{len(state.get('proposals') or [])} of {t.get('inScope', 0)} undetermined requirements "
            f"proposed, the others need a person; {t.get('components', 0)} components proposed, "
            f"{t.get('componentsOpen', 0)} without a result.",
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
        return "applicability"
    return "components"


def build() -> StateGraph[GraphState, RunContext, GraphState, GraphState]:
    graph = StateGraph(GraphState, context_schema=RunContext)
    graph.add_node("plan", plan)
    graph.add_node("applicability", applicability)
    graph.add_node("components", components)
    graph.add_node("finish", finish)
    graph.add_edge(START, "plan")
    graph.add_conditional_edges("plan", _next, ["applicability", "components"])
    graph.add_conditional_edges("applicability", _next, ["applicability", "components"])
    graph.add_edge("components", "finish")
    graph.add_edge("finish", END)
    return graph
