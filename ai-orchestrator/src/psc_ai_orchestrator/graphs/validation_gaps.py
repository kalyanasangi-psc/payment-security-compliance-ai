"""Validation & Gaps graph (HLD §4.2 graph 4; LLD §5.3), version 0.1.0.

plan -> index_evidence -> validate (one requirement per step, looping) -> report_interrupted ->
wait_for_review (human interrupt; Core resumes) -> finish.

For each requirement of the batch: ``get_evidence`` for the evidence the run
knows maps to it, ``validate_compliance_rule``, then the model drafts a finding, which goes to Core
as ``save_draft_finding``: a proposal; Core's transition service decides and G16 sends every AI
conclusion to an assessor. Low confidence, disagreement with the rules, refused model text or an
invalid model answer lead to ``request_human_review``. Tool results reach the model only as
delimited data; nothing they contain is checkpointed (the step is re-executed with the same
idempotency keys after a crash).

The graph's token has no ``catalogue:read`` (scope table v1), so ``get_requirement`` is not called;
the requirement is identified by id and pack. Phase 1 has no tool that lists a requirement's
evidence (retrieval is not available yet): the run learns evidence ids from the optional
``evidenceIds`` run input and reads their mappings.
"""

from __future__ import annotations

from typing import Any

from langgraph.graph import END, START, StateGraph
from langgraph.graph.state import CompiledStateGraph
from langgraph.runtime import Runtime
from langgraph.types import interrupt

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    ApplicableRequirements,
    Citation,
    CompleteRunInput,
    Envelope,
    Evidence,
    GetApplicableRequirementsInput,
    GetEvidenceInput,
    Page,
    ProposalVerdict,
    RequestHumanReviewInput,
    ReviewRequested,
    RuleResults,
    RunCompleted,
    SaveDraftFindingInput,
    ValidateComplianceRuleInput,
)
from psc_ai_orchestrator.gateway.schemas import DraftFinding
from psc_ai_orchestrator.gateway.types import Data, GatewayError, GatewayRequest, Instruction
from psc_ai_orchestrator.graphs.common import (
    MAX_REQUIREMENTS,
    Cursor,
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
)
from psc_ai_orchestrator.guard import text as text_guard

NAME = "validation_gaps"
VERSION = "0.1.0"

_VALIDATED = frozenset({"applicable", "conditionally_applicable"})
_CONCLUSIVE = frozenset({"satisfied", "not_satisfied"})
_FAILED = frozenset({"false", "fail", "failed"})
_PASSED = frozenset({"true", "pass", "passed"})

# Fixed platform texts (never model text) for fallbacks and review reasons.
FALLBACK_RATIONALE = {
    "OUTPUT_INVALID": "The model answer did not match its schema after repair attempts; an assessor "
    "reviews this requirement.",
    "DLP_REFUSED": "The requirement data could not be sent to the model; an assessor reviews this "
    "requirement.",
    "TEXT_REFUSED": "The drafted rationale did not pass the platform text checks; an assessor reviews this "
    "requirement.",
    "CORE_REFUSED": "The drafted finding was not accepted by the platform checks; an assessor reviews this "
    "requirement.",
    "TOOL_REFUSED": "The pinned rule results could not be read for this requirement; an assessor reviews it.",
}
REVIEW_REASON = {
    "low_confidence": "Low confidence in the drafted finding; assessor review requested.",
    "rules_disagree": "The drafted finding disagrees with the pinned rule results; assessor review "
    "requested.",
    "model_flagged": "The drafted finding asks for human review.",
    "fallback": "No usable model draft for this requirement; assessor review requested.",
    "unsupported_conclusion": "A conclusion was drafted without cited evidence of this requirement; "
    "assessor review requested.",
    "tool_refused": "Data for this requirement could not be read during validation; assessor review "
    "requested.",
    "proposal_refused": "The drafted finding for this requirement was not recorded; assessor review "
    "requested.",
    "unresolved": "This requirement still needs human review after validation; assessor review requested.",
    "evidence_truncated": "Not all current evidence of this requirement could be given to the validation "
    "run; assessor review requested.",
}
MAX_PAGES = 1000  # enumeration bound (100,000 rows); more ends the run as failed, never truncated


def _ctx(runtime: Runtime[RunContext]) -> RunContext:
    return runtime.context


def plan(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    """Enumerates every requirement of the version. Those whose applicability is resolved as
    applicable are validated; the others are counted and reported in ``complete_run``."""
    ctx = _ctx(runtime)
    boundary(ctx)
    batch: list[str] = []
    total = 0
    pack = ""
    cursor: str | None = None
    for page_no in range(MAX_PAGES):
        result = ctx.tools.call(
            ctx.thread_id,
            "get_applicable_requirements",
            GetApplicableRequirementsInput(page=Page(limit=100, cursor=cursor)),
            ApplicableRequirements,
            step=f"plan|page|{page_no}|{cursor or ''}",
            log=ctx.log,
        ).data
        for item in result.items:
            total += 1
            if item.applicability in _VALIDATED:
                if len(batch) >= MAX_REQUIREMENTS:
                    raise RunStoppedError("failed", "TOO_MANY_REQUIREMENTS")
                batch.append(item.requirementId)
                pack = pack or item.packId
        cursor = result.nextCursor
        if cursor is None:
            break
    else:
        raise RunStoppedError("failed", "TOO_MANY_REQUIREMENTS")
    return dict(
        check_state(
            {
                "cut": _cut(
                    batch, list(state.get("truncatedEvidence") or []), bool(state.get("truncationOverflow"))
                ),
                "threadId": ctx.thread_id,
                "assessmentVersionId": ctx.assessment_version_id,
                "graphVersion": ctx.graph_version,
                "packId": pack or "none",
                "cursor": {"phase": "validate", "requirementBatch": batch, "position": 0},
                "totals": {"enumerated": total, "inScope": len(batch)},
                "proposals": [],
                "escalations": [],
                "unescalated": [],
                "counters": counters(state, ctx),
                "lastError": None,
            }
        )
    )


def _cut(batch: list[str], listed: list[str], overflow: bool) -> list[str]:
    """Batch requirements whose evidence Core cut. With an overflow, every batch requirement after
    the last listed one (plan order) is cut too; if that one is not in the batch, all are (safe)."""
    cut = [r for r in batch if r in set(listed)]
    if overflow:
        last = listed[-1] if listed else None
        start = batch.index(last) + 1 if last in batch else 0
        cut += [r for r in batch[start:] if r not in cut]
    return [r for r in batch if r in set(cut)]


def index_evidence(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = _ctx(runtime)
    boundary(ctx)
    batch = set((state.get("cursor") or {}).get("requirementBatch", []))
    index: dict[str, list[str]] = {}
    for evidence_id in state.get("inputEvidence") or []:
        try:
            evidence = ctx.tools.call(
                ctx.thread_id,
                "get_evidence",
                GetEvidenceInput(evidenceId=evidence_id),
                Evidence,
                step=f"index|{evidence_id}",
                log=ctx.log,
            ).data
        except ToolRefusedError as e:
            if e.status == 401:
                raise
            continue
        for mapped in _mapped_requirements(evidence):
            listed = index.setdefault(mapped, []) if mapped in batch else None
            if listed is not None and evidence_id not in listed:
                if len(listed) < ctx.limits.max_evidence_per_requirement:
                    listed.append(evidence_id)
    return dict(check_state({"evidenceIndex": index, "counters": counters(state, ctx)}))


def _mapped_requirements(evidence: Evidence) -> list[str]:
    raw = evidence.mappings.get("requirements")
    if not isinstance(raw, list):
        return []
    out = []
    for item in raw:
        if isinstance(item, dict) and isinstance(item.get("requirementId"), str):
            out.append(item["requirementId"])
    return out


def _draft(
    ctx: RunContext, requirement: dict[str, str], evidence: list[Evidence], rules: Envelope[RuleResults]
) -> tuple[DraftFinding | None, str]:
    parts: list[Data | Instruction] = [
        Instruction("draft_finding_task"),
        Data("requirement", "platform", requirement),
    ]
    parts.extend(Data("evidence", "untrusted_tenant_content", e.model_dump(mode="json")) for e in evidence)
    parts.append(Data("rule_results", rules.trust, rules.data.model_dump(mode="json")))
    ctx.check_stop()
    try:
        response = ctx.gateway.complete(
            GatewayRequest(
                task_type="draft_finding",
                parts=tuple(parts),
                thread_id=ctx.thread_id,
                tenant_id=ctx.tenant_id,
                assessment_version_id=ctx.assessment_version_id,
            ),
            DraftFinding,
            stop=ctx.stop,
        )
    except GatewayError as e:
        if e.code in ("BUDGET_EXCEEDED", "MODEL_UNAVAILABLE"):
            raise RunStoppedError("failed", e.code) from None
        return None, e.code
    return response.output, "ok"


def _finding(
    requirement_id: str,
    draft: DraftFinding,
    evidence_ids: set[str],
    rule_results: list[str],
    threshold: float,
) -> tuple[SaveDraftFindingInput, list[str]]:
    """Local guards over the model's draft. Returns the proposal and the review reasons."""
    reasons: list[str] = []
    citations = [Citation(kind="catalogue", ref=requirement_id)]
    for c in draft.citations:
        # Only identifiers the model was shown: no invented or foreign citations.
        if c.kind == "evidence" and c.ref in evidence_ids and c not in citations:
            citations.append(c)
    status = draft.proposedStatus
    cited_evidence = any(c.kind == "evidence" for c in citations)
    if status in _CONCLUSIVE and not cited_evidence:
        status = "insufficient_evidence"
        reasons.append("unsupported_conclusion")
    if (status == "satisfied" and any(r in _FAILED for r in rule_results)) or (
        status == "not_satisfied" and rule_results and all(r in _PASSED for r in rule_results)
    ):
        reasons.append("rules_disagree")
    if draft.confidence < threshold:
        reasons.append("low_confidence")
    if draft.needsHumanReview:
        reasons.append("model_flagged")
    rationale = draft.rationale
    if text_guard.problem(rationale) is not None:
        status = "assessor_review_required"
        rationale = FALLBACK_RATIONALE["TEXT_REFUSED"]
        reasons.append("fallback")
    return (
        SaveDraftFindingInput(
            requirementId=requirement_id, proposedStatus=status, rationale=rationale, citations=citations
        ),
        reasons,
    )


def _fallback(requirement_id: str, code: str) -> SaveDraftFindingInput:
    return SaveDraftFindingInput(
        requirementId=requirement_id,
        proposedStatus="assessor_review_required",
        rationale=FALLBACK_RATIONALE[code],
        citations=[Citation(kind="catalogue", ref=requirement_id)],
    )


def _propose(ctx: RunContext, requirement_id: str, finding: SaveDraftFindingInput) -> tuple[str | None, bool]:
    """``save_draft_finding``; one fallback proposal after a guardrail refusal (LLD §13: re-propose
    once). Returns (proposal id, escalated); (None, False) when Core recorded nothing."""
    step = f"validate|{requirement_id}|save"
    for attempt, proposal in enumerate((finding, _fallback(requirement_id, "CORE_REFUSED"))):
        try:
            verdict = ctx.tools.call(
                ctx.thread_id,
                "save_draft_finding",
                proposal,
                ProposalVerdict,
                step=f"{step}|{attempt}",
                log=ctx.log,
            ).data
        except ToolRefusedError as e:
            _stop_on_run_refusal(e)
            if e.code == "GUARDRAIL_REJECTED" and attempt == 0:
                continue
            return None, False  # human-owned (409), not found: escalated by the caller
        return verdict.reviewId or requirement_id, verdict.verdict == "escalated"
    return None, False


def _stop_on_run_refusal(e: ToolRefusedError) -> None:
    """Refusals that concern the run, not the requirement, end the segment without advancing the
    cursor: the requirement is processed again when Core resumes the run."""
    if e.status == 401:
        raise RunStoppedError("token", "TOKEN_REFUSED") from None
    if e.code == "QUOTA_EXCEEDED":
        raise RunStoppedError("limit", "CORE_QUOTA") from None
    if e.code == "FORBIDDEN":
        raise RunStoppedError("limit", "RUN_NOT_ACTIVE") from None


def _escalate(ctx: RunContext, requirement_id: str, reason: str, attempt: str = "") -> bool:
    """``request_human_review`` with a fixed reason; False when Core did not accept it (the caller
    records the requirement as an unescalated item, reported in ``complete_run``)."""
    try:
        ctx.tools.call(
            ctx.thread_id,
            "request_human_review",
            RequestHumanReviewInput(subjectRef=requirement_id, reason=REVIEW_REASON[reason]),
            ReviewRequested,
            step=f"validate|{requirement_id}|review{'|' + attempt if attempt else ''}",
            log=ctx.log,
        )
        return True
    except ToolRefusedError as e:
        if e.status == 401:
            raise RunStoppedError("token", "TOKEN_REFUSED") from None
        return False  # per-run review limit (10), not found: recorded, never dropped silently


def validate(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = _ctx(runtime)
    boundary(ctx)
    cursor: Cursor = Cursor(**(state.get("cursor") or {}))
    batch = list(cursor.get("requirementBatch", []))
    position = int(cursor.get("position", 0))
    requirement_id = batch[position]
    pack = state.get("packId", "none")
    proposals = list(state.get("proposals") or [])
    escalations = list(state.get("escalations") or [])
    unescalated = list(state.get("unescalated") or [])
    last_error = None
    if requirement_id in set(state.get("cut") or []):
        # Evidence incomplete: no status proposal, only a review request (or an unreviewed entry).
        if _escalate(ctx, requirement_id, "evidence_truncated"):
            if requirement_id not in escalations:
                escalations.append(requirement_id)
        elif requirement_id not in unescalated:
            unescalated.append(requirement_id)
        cursor["position"] = position + 1
        return dict(
            check_state(
                {
                    "cursor": cursor,
                    "escalations": escalations,
                    "unescalated": unescalated,
                    "counters": counters(state, ctx),
                    "lastError": None,
                }
            )
        )
    reasons: list[str] = []
    # The graph's scopes have no catalogue:read (INTERNAL_TOOL_CONTRACTS §3), so the requirement is
    # described by its identifiers; its status came from get_applicable_requirements.
    requirement = {"requirementId": requirement_id, "packId": pack}
    evidence: list[Evidence] = []
    for evidence_id in (state.get("evidenceIndex") or {}).get(requirement_id, []):
        try:
            evidence.append(
                ctx.tools.call(
                    ctx.thread_id,
                    "get_evidence",
                    GetEvidenceInput(evidenceId=evidence_id),
                    Evidence,
                    step=f"validate|{requirement_id}|evidence|{evidence_id}",
                    log=ctx.log,
                ).data
            )
        except ToolRefusedError as e:
            _stop_on_run_refusal(e)
            reasons.append("tool_refused")
            last_error = {"code": e.code, "at": requirement_id}
    rules: Envelope[RuleResults] | None
    try:
        rules = ctx.tools.call(
            ctx.thread_id,
            "validate_compliance_rule",
            ValidateComplianceRuleInput(requirementId=requirement_id),
            RuleResults,
            step=f"validate|{requirement_id}|rules",
            log=ctx.log,
        )
    except ToolRefusedError as e:
        _stop_on_run_refusal(e)
        rules = None
        last_error = {"code": e.code, "at": requirement_id}
    if rules is None:
        finding, more = _fallback(requirement_id, "TOOL_REFUSED"), ["tool_refused"]
    else:
        draft, code = _draft(ctx, requirement, evidence, rules)
        if draft is None:
            finding, more = _fallback(requirement_id, code), ["fallback"]
            last_error = {"code": code, "at": requirement_id}
        else:
            finding, more = _finding(
                requirement_id,
                draft,
                {e.evidenceId for e in evidence},
                [r.result.lower() for r in rules.data.results],
                ctx.limits.review_confidence,
            )
            shown = frozenset({requirement_id, pack, *(e.evidenceId for e in evidence)})
            ctx.forward_model_requests(
                draft.toolRequests, f"validate|{requirement_id}", requirement_id, shown
            )
    reasons += more
    proposal, escalated = _propose(ctx, requirement_id, finding)
    if proposal is None:
        reasons.append("proposal_refused")
    else:
        proposals.append(proposal)
    if reasons:
        if _escalate(ctx, requirement_id, reasons[0]):
            escalated = True
        elif requirement_id not in unescalated:
            unescalated.append(requirement_id)
    if escalated and requirement_id not in escalations:
        escalations.append(requirement_id)
    cursor["position"] = position + 1
    return dict(
        check_state(
            {
                "cursor": cursor,
                "proposals": proposals,
                "escalations": escalations,
                "unescalated": unescalated,
                "counters": counters(state, ctx),
                "lastError": last_error,
            }
        )
    )


def summary(state: GraphState) -> str:
    """Platform text for ``complete_run``: what was processed, so nothing is omitted silently."""
    cursor = state.get("cursor") or {}
    totals = state.get("totals") or {}
    in_scope = len(cursor.get("requirementBatch", []))
    text = (
        f"Processed {int(cursor.get('position', 0))} of {in_scope} requirements resolved as applicable "
        f"({int(totals.get('enumerated', 0)) - in_scope} others enumerated, not in validation scope); "
        f"{len(state.get('escalations') or [])} escalated for human review; "
        f"{len(state.get('unescalated') or [])} needing review that the platform did not accept as a "
        "request (listed in unreviewedRequirements)."
    )
    if text_guard.problem(text) is not None:  # fixed text; a change that trips the checks is a bug
        raise RunStoppedError("failed", "SUMMARY_REFUSED")
    return text


def _complete(ctx: RunContext, outcome: str, step: str, state: GraphState) -> None:
    ctx.tools.call(
        ctx.thread_id,
        "complete_run",
        CompleteRunInput(
            outcome=outcome,  # type: ignore[arg-type]
            summary=summary(state),
            unreviewedRequirements=list(dict.fromkeys(state.get("unescalated") or [])) or None,
        ),
        RunCompleted,
        step=step,
        log=ctx.log,
    )


def _all_processed(state: GraphState) -> bool:
    cursor = state.get("cursor") or {}
    return int(cursor.get("position", 0)) >= len(cursor.get("requirementBatch", []))


def report_interrupted(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = _ctx(runtime)
    boundary(ctx)
    _complete(ctx, "interrupted", f"complete|interrupted|{ctx.segment}", state)
    return dict(
        check_state({"cursor": {**(state.get("cursor") or {}), "phase": "review"}, "outcome": "interrupted"})
    )


def wait_for_review(state: GraphState) -> dict[str, Any]:
    # The interrupt value is checkpointed: identifiers only. Core resumes the run (new segment).
    interrupt({"awaiting": "review", "escalations": len(state.get("escalations") or [])})
    return dict(check_state({"cursor": {**(state.get("cursor") or {}), "phase": "done"}}))


def finish(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = _ctx(runtime)
    boundary(ctx)
    if not _all_processed(state):  # never complete with unprocessed requirements
        raise RunStoppedError("limit", "UNPROCESSED_REQUIREMENTS")
    unescalated = list(state.get("unescalated") or [])
    if unescalated:
        # After Core's resume: one more attempt per requirement; whatever is still not accepted ends
        # the run as failed, naming the requirements, never as completed.
        remaining = [r for r in unescalated if not _escalate(ctx, r, "unresolved", "finish")]
        if remaining:
            _complete(
                ctx,
                "failed",
                f"complete|failed|unescalated|{ctx.segment}",
                {**state, "unescalated": remaining},
            )
            raise RunStoppedError("failed_reported", "UNESCALATED_REQUIREMENTS")
        state = {**state, "unescalated": []}
    _complete(ctx, "completed", f"complete|completed|{ctx.segment}", state)
    return dict(check_state({"outcome": "completed", "unescalated": [], "counters": counters(state, ctx)}))


def _next(state: GraphState) -> str:
    if not _all_processed(state):
        return "validate"
    # Anything escalated or needing review that could not be escalated waits for people (Core's
    # resume); the interrupted complete_run names the unescalated requirements.
    return "report_interrupted" if state.get("escalations") or state.get("unescalated") else "finish"


def build() -> StateGraph[GraphState, RunContext, GraphState, GraphState]:
    graph = StateGraph(GraphState, context_schema=RunContext)
    graph.add_node("plan", plan)
    graph.add_node("index_evidence", index_evidence)
    graph.add_node("validate", validate)
    graph.add_node("report_interrupted", report_interrupted)
    graph.add_node("wait_for_review", wait_for_review)
    graph.add_node("finish", finish)
    graph.add_edge(START, "plan")
    graph.add_edge("plan", "index_evidence")
    graph.add_conditional_edges("index_evidence", _next, ["validate", "report_interrupted", "finish"])
    graph.add_conditional_edges("validate", _next, ["validate", "report_interrupted", "finish"])
    graph.add_edge("report_interrupted", "wait_for_review")
    graph.add_edge("wait_for_review", "finish")
    graph.add_edge("finish", END)
    return graph


Compiled = CompiledStateGraph[GraphState, RunContext, GraphState, GraphState]
