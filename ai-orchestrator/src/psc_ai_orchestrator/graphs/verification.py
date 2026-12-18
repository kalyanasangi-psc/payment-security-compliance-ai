"""Verification graph (HLD §4.2, ADR-0003 §3 / AR-38), version 0.1.0.

An independent review of one conclusion: the subject requirement is bound by Core at run start
(SR-10) and arrives as the ``requirementId`` input. Its own prompt set; no state shared with the graph
that produced the conclusion, and it never reads that graph's rationale.

verify (rerun_rules -> independent_review_prompt -> compare -> propose_verification_result) -> finish.
The steps run in one node so that tool results and model output are never checkpointed. The graph's
scopes have no ``catalogue:read``: the requirement is described by its status row.
"""

from __future__ import annotations

from typing import Any

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    ApplicableRequirements,
    CompleteRunInput,
    GetApplicableRequirementsInput,
    Page,
    ProposeVerificationResultInput,
    RequirementStatus,
    RuleResults,
    RunCompleted,
    Trust,
    ValidateComplianceRuleInput,
    VerificationRecorded,
)
from psc_ai_orchestrator.gateway.schemas import VerificationReview
from psc_ai_orchestrator.gateway.types import Data, GatewayError, GatewayRequest, Instruction
from psc_ai_orchestrator.graphs.common import (
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
)
from psc_ai_orchestrator.guard import text as text_guard

NAME = "verification"
VERSION = "0.1.0"

_FAILED = frozenset({"false", "fail", "failed"})
_PASSED = frozenset({"true", "pass", "passed"})
REASONS = {
    "model": "The independent review could not produce a usable answer; a reviewer decides.",
    "text": "The independent review's reasons did not pass the platform text checks; a reviewer decides.",
    "rules": "The pinned rule results contradict the current proposed status.",
    "missing": "The subject requirement has no current status on this assessment version.",
}


def _status(ctx: RunContext, requirement_id: str) -> tuple[RequirementStatus, Trust] | None:
    """The subject's status row and the trust of the envelope it came in."""
    cursor: str | None = None
    for page_no in range(1000):
        page = ctx.tools.call(
            ctx.thread_id,
            "get_applicable_requirements",
            GetApplicableRequirementsInput(page=Page(limit=100, cursor=cursor)),
            ApplicableRequirements,
            step=f"verify|status|{page_no}|{cursor or ''}",
            log=ctx.log,
        )
        for item in page.data.items:
            if item.requirementId == requirement_id:
                return item, page.trust
        cursor = page.data.nextCursor
        if cursor is None:
            return None
    raise RunStoppedError("failed", "TOO_MANY_REQUIREMENTS")


def _compare(review: VerificationReview | None, status: str, results: list[str]) -> tuple[str, str]:
    """Deterministic comparison: rules that contradict the status override an ``agree``."""
    contradicts = (status == "satisfied" and any(r in _FAILED for r in results)) or (
        status == "not_satisfied" and bool(results) and all(r in _PASSED for r in results)
    )
    if review is None:
        return "insufficient", REASONS["model"]
    if contradicts and review.outcome == "agree":
        return "disagree", REASONS["rules"]
    if text_guard.problem(review.reasons) is not None:
        return ("insufficient" if review.outcome == "agree" else review.outcome), REASONS["text"]
    return review.outcome, review.reasons


def verify(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    requirement_id = state.get("requirementId", "")
    last_error = None
    # Any refusal ends the run as failed: a verification run that recorded no result must never
    # report itself completed (Core's review of the conclusion stays open).
    try:
        # rerun_rules
        rules = ctx.tools.call(
            ctx.thread_id,
            "validate_compliance_rule",
            ValidateComplianceRuleInput(requirementId=requirement_id),
            RuleResults,
            step=f"verify|{requirement_id}|rules",
            log=ctx.log,
        )
        found = _status(ctx, requirement_id)
        review: VerificationReview | None = None
        if found is None:
            outcome, reasons = "insufficient", REASONS["missing"]
        else:
            status, status_trust = found
            # independent_review_prompt
            ctx.check_stop()
            try:
                review = ctx.gateway.complete(
                    GatewayRequest(
                        task_type="verification_review",
                        parts=(
                            Instruction("verification_task"),
                            Data("requirement_status", status_trust, status.model_dump(mode="json")),
                            Data("rule_results", rules.trust, rules.data.model_dump(mode="json")),
                        ),
                        thread_id=ctx.thread_id,
                        tenant_id=ctx.tenant_id,
                        assessment_version_id=ctx.assessment_version_id,
                    ),
                    VerificationReview,
                    stop=ctx.stop,
                ).output
            except GatewayError as e:
                if e.code in ("BUDGET_EXCEEDED", "MODEL_UNAVAILABLE"):
                    raise RunStoppedError("failed", e.code) from None
                last_error = {"code": e.code, "at": requirement_id}
            # compare
            results = [r.result.lower() for r in rules.data.results]
            outcome, reasons = _compare(review, status.finding, results)
            if review is not None:
                shown = frozenset({requirement_id, status.packId})
                ctx.forward_model_requests(
                    review.toolRequests, f"verify|{requirement_id}", requirement_id, shown
                )
        # propose_verification_result
        ctx.tools.call(
            ctx.thread_id,
            "propose_verification_result",
            ProposeVerificationResultInput(outcome=outcome, reasons=reasons),  # type: ignore[arg-type]
            VerificationRecorded,
            step=f"verify|{requirement_id}|propose",
            log=ctx.log,
        )
    except ToolRefusedError as e:
        if e.status == 401:
            raise RunStoppedError("token", "TOKEN_REFUSED") from None
        raise RunStoppedError("failed", e.code) from None
    return dict(
        check_state({"counters": counters(state, ctx), "lastError": last_error, "cursor": {"phase": "done"}})
    )


def finish(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    ctx.tools.call(
        ctx.thread_id,
        "complete_run",
        CompleteRunInput(outcome="completed"),
        RunCompleted,
        step=f"complete|completed|{ctx.segment}",
        log=ctx.log,
    )
    return dict(check_state({"outcome": "completed", "counters": counters(state, ctx)}))


def build() -> StateGraph[GraphState, RunContext, GraphState, GraphState]:
    graph = StateGraph(GraphState, context_schema=RunContext)
    graph.add_node("verify", verify)
    graph.add_node("finish", finish)
    graph.add_edge(START, "verify")
    graph.add_edge("verify", "finish")
    graph.add_edge("finish", END)
    return graph
