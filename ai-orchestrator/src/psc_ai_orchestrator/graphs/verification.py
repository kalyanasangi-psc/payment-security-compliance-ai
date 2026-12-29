"""Verification graph (HLD §4.2, ADR-0003 §3 / AR-38), version 0.2.0.

An independent review of one conclusion: the subject requirement is bound by Core at run start
(SR-10) and arrives as the ``requirementId`` input, with the ids of its evidence. It reads the same
requirement, evidence text and rule results as the graph that produced the conclusion, with its own prompt
set; no state is shared with that graph and it never reads that graph's rationale. An opinion about
evidence needs a quote that stands in it.

verify (rerun_rules -> independent_review_prompt -> compare -> propose_verification_result) -> finish.
The steps run in one node so that tool results and model output are never checkpointed.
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
    Quote,
    RequirementStatus,
    RuleResults,
    RunCompleted,
    Trust,
    ValidateComplianceRuleInput,
    VerificationRecorded,
)
from psc_ai_orchestrator.gateway.schemas import VerificationReview
from psc_ai_orchestrator.gateway.types import Data, GatewayError, Instruction
from psc_ai_orchestrator.graphs.common import (
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
)
from psc_ai_orchestrator.graphs.reading import (
    IncompleteEvidenceError,
    Reading,
    evidence_read,
    quotes_hold,
    read_evidence,
    read_requirement,
    requirement_data,
)
from psc_ai_orchestrator.guard import text as text_guard

NAME = "verification"
VERSION = "0.2.0"

_FAILED = frozenset({"false", "fail", "failed"})
_PASSED = frozenset({"true", "pass", "passed"})
REASONS = {
    "model": "The independent review could not produce a usable answer; a reviewer decides.",
    "text": "The independent review's reasons did not pass the platform text checks; a reviewer decides.",
    "rules": "The pinned rule results contradict the current proposed status.",
    "quote": "The independent review quoted no passage that is in the evidence; a reviewer decides.",
    "unread": "The text of the evidence could not be read completely; a reviewer decides.",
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


def _compare(
    review: VerificationReview, status: str, results: list[str], readings: dict[str, Reading]
) -> tuple[str, str]:
    """Deterministic comparison: rules that contradict the status override an ``agree``."""
    contradicts = (status == "satisfied" and any(r in _FAILED for r in results)) or (
        status == "not_satisfied" and bool(results) and all(r in _PASSED for r in results)
    )
    if not quotes_hold(review.quotes, readings) or (
        readings and not review.quotes and review.outcome != "insufficient"
    ):
        return "insufficient", REASONS["quote"]
    if contradicts and review.outcome == "agree":
        return "disagree", REASONS["rules"]
    if text_guard.problem(review.reasons) is not None:
        return ("insufficient" if review.outcome == "agree" else review.outcome), REASONS["text"]
    return review.outcome, review.reasons


def verify(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    requirement_id = state.get("requirementId", "")
    step = f"verify|{requirement_id}"
    last_error = None
    quotes: list[Quote] = []
    finding: str | None = None
    readings: dict[str, Reading] = {}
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
            try:
                if state.get("truncatedEvidence"):
                    raise IncompleteEvidenceError("EVIDENCE_TRUNCATED")
                readings = {
                    r.evidence_id: r for r in read_evidence(ctx, state.get("inputEvidence") or [], step)
                }
                requirement = read_requirement(ctx, status.packId, requirement_id, step)
                # independent_review_prompt
                response = ctx.ask(
                    "verification_review",
                    [
                        Instruction("verification_task"),
                        *requirement_data(requirement),
                        Data("requirement_status", status_trust, status.model_dump(mode="json")),
                        *(r.data() for r in readings.values()),
                        Data("rule_results", rules.trust, rules.data.model_dump(mode="json")),
                    ],
                    VerificationReview,
                    step=step,
                    requirement_id=requirement_id,
                )
                if response.withheld_units:
                    raise IncompleteEvidenceError("DLP_REFUSED")
                review = response.output
                finding = status.proposedFinding or status.finding
            except IncompleteEvidenceError as e:
                last_error = {"code": e.code, "at": requirement_id}
                outcome, reasons = "insufficient", REASONS["unread"]
            except GatewayError as e:
                if e.code in ("BUDGET_EXCEEDED", "MODEL_UNAVAILABLE"):
                    raise RunStoppedError("failed", e.code) from None
                last_error = {"code": e.code, "at": requirement_id}
                outcome, reasons = "insufficient", REASONS["model"]
            if review is not None:
                # compare
                results = [r.result.lower() for r in rules.data.results]
                outcome, reasons = _compare(review, finding or status.finding, results, readings)
                if quotes_hold(review.quotes, readings):
                    quotes = list(dict.fromkeys(review.quotes))
                shown = frozenset({requirement_id, status.packId, *readings})
                ctx.forward_model_requests(review.toolRequests, step, requirement_id, shown)
        # propose_verification_result
        ctx.tools.call(
            ctx.thread_id,
            "propose_verification_result",
            ProposeVerificationResultInput(
                outcome=outcome,  # type: ignore[arg-type]
                reasons=reasons,
                finding=finding,
                quotes=quotes or None,
                evidenceRead=evidence_read(readings.values()) if review is not None else None,
            ),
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
