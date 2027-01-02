"""Validation & Gaps graph (HLD §4.2 graph 4; LLD §5.3), version 0.4.0.

plan -> index_evidence -> validate (one requirement per step, looping) -> report_interrupted ->
wait_for_review (human interrupt; Core resumes) -> finish.

For each requirement of the batch: ``get_requirement``, the text of the evidence the run knows maps to
it (``get_evidence``, page by page) and ``validate_compliance_rule``; then one model call suggests
answers to the pack's questions, a finding and, for a gap, a measure. All go to Core as proposals:
``save_answer_suggestion`` and ``propose_remediation`` wait for a person, and ``save_draft_finding`` is
decided by Core's transition service, where G16 sends every AI conclusion to an assessor.

Every quote is looked up in the text the model was given; Core looks it up again. A finding with a
quote that is not there is dropped as a whole. Of evidence that is too long the model sees the passages
that fit best (``search_customer_documents``) and may suggest answers, but no finding. Guidance of the
pack (``search_authoritative_knowledge``) explains a requirement and is never evidence. Unreadable or
too long evidence, low confidence,
disagreement with the rules, refused model text or an invalid model answer lead to
``request_human_review``. Tool results reach the model only as delimited data; nothing they contain is
checkpointed (the step is re-executed with the same idempotency keys after a crash).

A large standard is judged in parts: with the run input ``requirementIds`` the run is for these
requirements only. It does not wait for people but ends, so that the next part can start.

The run learns evidence ids from the optional ``evidenceIds`` run input and reads their mappings.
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
    Guidance,
    Page,
    ProcedureJudgement,
    ProposalVerdict,
    ProposeRemediationInput,
    RequestHumanReviewInput,
    Requirement,
    ReviewRequested,
    RuleResults,
    RunCompleted,
    SaveAnswerSuggestionInput,
    SaveDraftFindingInput,
    SuggestedAnswer,
    SuggestedDate,
    SuggestionSaved,
    TestingProcedure,
    ValidateComplianceRuleInput,
)
from psc_ai_orchestrator.gateway.schemas import DraftFinding
from psc_ai_orchestrator.gateway.types import Data, GatewayError, Instruction, Part
from psc_ai_orchestrator.graphs.common import (
    MAX_REQUIREMENTS,
    Cursor,
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
    stop_on_run_refusal,
)
from psc_ai_orchestrator.graphs.reading import (
    IncompleteEvidenceError,
    Reading,
    evidence_read,
    guidance_data,
    is_date,
    quotes_hold,
    read_evidence,
    read_guidance,
    read_parts,
    read_requirement,
    requirement_data,
)
from psc_ai_orchestrator.guard import text as text_guard

NAME = "validation_gaps"
VERSION = "0.4.0"

_VALIDATED = frozenset({"applicable", "conditionally_applicable"})
_CONCLUSIVE = frozenset({"satisfied", "not_satisfied"})
# What no document replaces.
_BY_A_PERSON = frozenset({"interview", "observation"})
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
    "MODEL_REFUSED": "The model declined to answer; an assessor reviews this requirement.",
    "QUOTE_UNVERIFIED": "The drafted finding quoted words that are not in the evidence; an assessor "
    "reviews this requirement.",
    "EVIDENCE_PARTIAL": "The evidence of this requirement is too long for the model, which saw only the "
    "passages that fit best; an assessor reviews this requirement.",
    "TOOL_REFUSED": "The pinned rule results could not be read for this requirement; an assessor reviews it.",
}
REVIEW_REASON = {
    "low_confidence": "Low confidence in the drafted finding; assessor review requested.",
    "rules_disagree": "The drafted finding disagrees with the pinned rule results; assessor review "
    "requested.",
    "model_flagged": "The drafted finding asks for human review.",
    "fallback": "No usable model draft for this requirement; assessor review requested.",
    "unsupported_conclusion": "A conclusion was drafted without a passage of this requirement's evidence; "
    "assessor review requested.",
    "procedures_incomplete": "The draft did not judge every testing procedure of this requirement in a "
    "usable way; assessor review requested.",
    "procedures_open": "The drafted conclusion does not follow from the testing procedures; assessor review "
    "requested.",
    "quote_unverified": "The draft quoted words that are not in the evidence, so that part was dropped; "
    "assessor review requested.",
    "answers_refused": "Suggested answers for this requirement were not recorded; assessor review requested.",
    "evidence_unread": "The text of this requirement's evidence could not be read completely, so nothing "
    "was suggested; assessor review requested.",
    "evidence_partial": "The evidence of this requirement is too long to be read completely; answers were "
    "suggested from the passages that fit best, and assessor review is requested.",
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
    wanted = state.get("inputRequirements")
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
            if item.applicability in _VALIDATED and (wanted is None or item.requirementId in wanted):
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
            stop_on_run_refusal(e)  # never go on as if the rest of the evidence were not there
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
    ctx: RunContext,
    requirement: Requirement,
    readings: list[Reading],
    rules: Envelope[RuleResults],
    guidance: list[Guidance],
    step: str,
) -> tuple[DraftFinding | None, str]:
    parts: list[Part] = [Instruction("draft_finding_task"), *requirement_data(requirement)]
    parts.extend(guidance_data(guidance))
    parts.extend(r.data() for r in readings)
    parts.append(Data("rule_results", rules.trust, rules.data.model_dump(mode="json")))
    try:
        response = ctx.ask(
            "draft_finding", parts, DraftFinding, step=step, requirement_id=requirement.requirementId
        )
    except GatewayError as e:
        if e.code in ("BUDGET_EXCEEDED", "MODEL_UNAVAILABLE"):
            raise RunStoppedError("failed", e.code) from None
        return None, e.code
    if response.withheld_units:
        # DLP kept a part from the model: its answer rests on less than there is.
        return None, "DLP_REFUSED"
    return response.output, "ok"


def _suggestions(
    requirement: Requirement, draft: DraftFinding, readings: dict[str, Reading]
) -> tuple[list[SaveAnswerSuggestionInput], bool]:
    """The model's answers that name a question of the pack, have its type and rest on words of that
    evidence; and whether any answer or date was dropped."""
    questions = {
        (d.definitionId, q.fact): q.type for d in requirement.evidenceDefinitions for q in d.questions
    }
    dropped = False
    grouped: dict[tuple[str, str], dict[str, SuggestedAnswer]] = {}
    for a in draft.answers:
        reading = readings.get(a.evidenceId)
        expected = questions.get((a.definitionId, a.fact))
        answers = grouped.setdefault((a.evidenceId, a.definitionId), {})
        if (
            reading is None
            or expected != ("boolean" if isinstance(a.value, bool) else "integer")
            or a.fact in answers
            or not reading.holds(a.quote)
        ):
            dropped = True
            continue
        answers[a.fact] = SuggestedAnswer(fact=a.fact, value=a.value, quote=a.quote)
    dates: dict[str, SuggestedDate] = {}
    for d in draft.evidenceDates:
        reading = readings.get(d.evidenceId)
        if reading is None or not is_date(d.date) or not reading.holds(d.quote):
            dropped = True
            continue
        dates[d.evidenceId] = SuggestedDate(date=d.date, quote=d.quote)
    return [
        SaveAnswerSuggestionInput(
            requirementId=requirement.requirementId,
            evidenceId=evidence_id,
            evidenceVersion=readings[evidence_id].version,
            definitionId=definition_id,
            answers=list(answers.values()),
            evidenceDate=dates.get(evidence_id),
        )
        for (evidence_id, definition_id), answers in grouped.items()
        if answers
    ], dropped


def _finding(
    requirement_id: str,
    draft: DraftFinding,
    readings: dict[str, Reading],
    guidance: list[Guidance],
    rule_results: list[str],
    testing: list[TestingProcedure],
    threshold: float,
) -> tuple[SaveDraftFindingInput, list[str]]:
    """Local guards over the model's draft. Returns the proposal and the review reasons."""
    if not quotes_hold(draft.quotes, readings):
        return _fallback(requirement_id, "QUOTE_UNVERIFIED"), ["quote_unverified"]
    reasons: list[str] = []
    procedures, problem = _procedures(draft, testing, readings)
    if problem is not None:
        reasons.append(problem)
    citations = [Citation(kind="catalogue", ref=requirement_id)]
    for c in draft.citations:
        # Only identifiers the model was shown: no invented or foreign citations.
        shown = (c.kind == "evidence" and c.ref in readings) or (
            c.kind == "knowledge" and any(c.ref == g.ref for g in guidance)
        )
        if shown and c not in citations:
            citations.append(c)
    # Evidence that is quoted, or that a procedure rests on, is cited: Core's rules then look at it too.
    used = [q.evidenceId for q in draft.quotes]
    used += [e for p in procedures or [] for e in p.evidenceIds]
    for ref in dict.fromkeys(used):
        c = Citation(kind="evidence", ref=ref)
        if c not in citations:
            citations.append(c)
    citations = [c for c in citations if c.kind != "knowledge"] + [
        c for c in citations if c.kind == "knowledge"
    ]
    citations = citations[:20]
    status = draft.proposedStatus
    cited_evidence = any(c.kind == "evidence" for c in citations)
    if status in _CONCLUSIVE and not (cited_evidence and draft.quotes):
        status = "insufficient_evidence"
        reasons.append("unsupported_conclusion")
    if status in _CONCLUSIVE and (
        procedures is None
        or (status == "satisfied" and any(p.result != "met" for p in procedures))
        or (status == "not_satisfied" and procedures and all(p.result != "not_met" for p in procedures))
    ):
        # Nothing is concluded while a testing procedure is open or says something else.
        status = "insufficient_evidence"
        if "procedures_incomplete" not in reasons:
            reasons.append("procedures_open")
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
            requirementId=requirement_id,
            proposedStatus=status,
            rationale=rationale,
            citations=citations,
            quotes=list(dict.fromkeys(draft.quotes)) or None,
            procedures=procedures or None,
        ),
        reasons,
    )


def _procedures(
    draft: DraftFinding, testing: list[TestingProcedure], readings: dict[str, Reading]
) -> tuple[list[ProcedureJudgement] | None, str | None]:
    """The model's judgement of every testing procedure, in the order of the catalogue. None when one is
    left out, named twice or invented, or rests on evidence or words the platform cannot use."""
    said = {p.procedureId: p for p in draft.procedures}
    expected = [p.procedureId for p in testing]
    if len(said) != len(draft.procedures) or set(said) != set(expected):
        return None, "procedures_incomplete"
    for p in said.values():
        if not set(p.evidenceIds) <= set(readings) or text_guard.problem(p.reason) is not None:
            return None, "procedures_incomplete"
        if p.result != "not_shown" and not p.evidenceIds:
            return None, "procedures_incomplete"
    by_person = {p.procedureId for p in testing if set(p.procedureTypes) <= _BY_A_PERSON}
    return [
        # What a document says about an interview does not carry it out.
        said[i].model_copy(update={"result": "not_shown"})
        if i in by_person and said[i].result == "met"
        else said[i]
        for i in expected
    ], None


def _fallback(requirement_id: str, code: str) -> SaveDraftFindingInput:
    return SaveDraftFindingInput(
        requirementId=requirement_id,
        proposedStatus="assessor_review_required",
        rationale=FALLBACK_RATIONALE[code],
        citations=[Citation(kind="catalogue", ref=requirement_id)],
    )


def _propose(
    ctx: RunContext, requirement_id: str, finding: SaveDraftFindingInput
) -> tuple[str | None, bool, bool]:
    """``save_draft_finding``; one fallback proposal after a guardrail refusal (LLD §13: re-propose
    once). Returns (proposal id, escalated, whether Core took the finding itself and not the fallback);
    no id when Core recorded nothing."""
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
            stop_on_run_refusal(e)
            if e.code == "GUARDRAIL_REJECTED" and attempt == 0:
                continue
            return None, False, False  # human-owned (409), not found: escalated by the caller
        return verdict.reviewId or requirement_id, verdict.verdict == "escalated", attempt == 0
    return None, False, False


def _suggest(
    ctx: RunContext, requirement_id: str, suggestions: list[SaveAnswerSuggestionInput]
) -> str | None:
    """Sends the suggested answers; the code of the last refusal, if any."""
    refused = None
    for s in suggestions:
        try:
            ctx.tools.call(
                ctx.thread_id,
                "save_answer_suggestion",
                s,
                SuggestionSaved,
                step=f"validate|{requirement_id}|answers|{s.evidenceId}|{s.definitionId}",
                log=ctx.log,
            )
        except ToolRefusedError as e:
            stop_on_run_refusal(e)
            refused = e.code
    return refused


def _measure(ctx: RunContext, requirement_id: str, draft: DraftFinding, status: str) -> str | None:
    """A suggested measure for a requirement that is not shown to be met. The gap is visible without
    it, so a refusal is only noted."""
    m = draft.measure
    if m is None or status not in ("not_satisfied", "insufficient_evidence", "missing_evidence"):
        return None
    if text_guard.problem(m.recommendation) or text_guard.problem(m.securityImpact):
        return "MEASURE_TEXT_REFUSED"
    try:
        ctx.tools.call(
            ctx.thread_id,
            "propose_remediation",
            ProposeRemediationInput(requirementId=requirement_id, **m.model_dump()),
            SuggestionSaved,
            step=f"validate|{requirement_id}|measure",
            log=ctx.log,
        )
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        return e.code
    return None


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
    step = f"validate|{requirement_id}"

    def left_to_a_person(reason: str, error: dict[str, str] | None) -> dict[str, Any]:
        # Evidence incomplete: no proposal, only a review request (or an unreviewed entry).
        if _escalate(ctx, requirement_id, reason):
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
                    "lastError": error,
                }
            )
        )

    partial = False
    if requirement_id in set(state.get("cut") or []):
        return left_to_a_person("evidence_truncated", None)
    try:
        evidence_ids = (state.get("evidenceIndex") or {}).get(requirement_id, [])
        read = read_evidence(ctx, evidence_ids, step)
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        raise
    except IncompleteEvidenceError as e:
        if e.code != "EVIDENCE_TOO_LONG":
            return left_to_a_person("evidence_unread", {"code": e.code, "at": requirement_id})
        read, partial = [], True
    guidance: list[Guidance] = []
    readings = {r.evidence_id: r for r in read}
    reasons: list[str] = []
    draft: DraftFinding | None = None
    try:
        requirement = read_requirement(ctx, pack, requirement_id, step)
        if partial:
            read = read_parts(ctx, requirement, evidence_ids, step)
            readings = {r.evidence_id: r for r in read}
        if partial and not read:
            return left_to_a_person("evidence_unread", {"code": "EVIDENCE_TOO_LONG", "at": requirement_id})
        if read and ctx.gateway.stays_here:  # without evidence there is nothing to judge
            guidance = read_guidance(ctx, pack, requirement, step)
        rules = ctx.tools.call(
            ctx.thread_id,
            "validate_compliance_rule",
            ValidateComplianceRuleInput(requirementId=requirement_id),
            RuleResults,
            step=f"{step}|rules",
            log=ctx.log,
        )
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        last_error = {"code": e.code, "at": requirement_id}
        finding, more = _fallback(requirement_id, "TOOL_REFUSED"), ["tool_refused"]
    else:
        draft, code = _draft(ctx, requirement, read, rules, guidance, step)
        if draft is None:
            finding, more = _fallback(requirement_id, code), ["fallback"]
            last_error = {"code": code, "at": requirement_id}
        else:
            finding, more = _finding(
                requirement_id,
                draft,
                readings,
                guidance,
                [r.result.lower() for r in rules.data.results],
                requirement.testingProcedures,
                ctx.limits.review_confidence,
            )
            if partial:  # nothing is concluded from a part
                finding, more = _fallback(requirement_id, "EVIDENCE_PARTIAL"), ["evidence_partial"]
            suggestions, dropped = _suggestions(requirement, draft, readings)
            if dropped:
                more.append("quote_unverified")
            refused = _suggest(ctx, requirement_id, suggestions)
            if refused is not None:
                more.append("answers_refused")
                last_error = {"code": refused, "at": requirement_id}
            shown = frozenset({requirement_id, pack, *readings})
            ctx.forward_model_requests(draft.toolRequests, step, requirement_id, shown)
    reasons += more
    if draft is not None:
        finding = finding.model_copy(update={"evidenceRead": evidence_read(read)})
    proposal, escalated, taken = _propose(ctx, requirement_id, finding)
    if proposal is None:
        reasons.append("proposal_refused")
    else:
        proposals.append(proposal)
        # Nothing of a refused draft is used, not even its measure.
        if draft is not None and taken:
            code_ = _measure(ctx, requirement_id, draft, finding.proposedStatus)
            if code_ is not None:
                last_error = {"code": code_, "at": requirement_id}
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
        f"({int(totals.get('enumerated', 0)) - in_scope} others enumerated, not in the scope of this run); "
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
    if state.get("inputRequirements"):
        return "finish"  # the requests to people are made; the other parts do not wait for them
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
