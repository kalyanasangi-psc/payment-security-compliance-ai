"""What every graph node shares: the run context (never checkpointed), limits and state checks.

The :class:`RunContext` is passed as LangGraph's runtime *context*, not in ``configurable``: it holds
the tool client and gateway, so it must never be serialised. ``configurable`` holds only the thread
id, the assessment version id and the graph version (ADR-0018 rev 4). Graph state holds identifiers,
a cursor and counters only (LLD §5.2); :func:`check_state` enforces that after every node.
"""

from __future__ import annotations

import logging
import threading
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from typing import Any, TypedDict, TypeVar

from pydantic import BaseModel, ValidationError

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.core.client import CallLog, CoreToolClient, ToolError, ToolRefusedError
from psc_ai_orchestrator.core.models import (
    AiCallRecorded,
    Envelope,
    GetApplicableRequirementsInput,
    GetEvidenceInput,
    GetRequirementInput,
    RecordAiCallInput,
    ValidateComplianceRuleInput,
)
from psc_ai_orchestrator.gateway.audit import TraceRecord
from psc_ai_orchestrator.gateway.gateway import Gateway
from psc_ai_orchestrator.gateway.schemas import ToolRequest
from psc_ai_orchestrator.gateway.types import GatewayRequest, GatewayResponse, Part
from psc_ai_orchestrator.tokens import TokenStore

_LOG = logging.getLogger(__name__)
_T = TypeVar("_T", bound=BaseModel)

# Tools a model may ask the graph to call: reads and escalation only, and only when the run's token
# also carries them. Proposals are built by the graph from validated drafts, never forwarded from
# the model; completion is the graph's; refresh_obo returns a token and is never model-callable.
MODEL_REQUESTABLE = frozenset(
    {
        "get_requirement",
        "get_applicable_requirements",
        "get_evidence",
        "validate_compliance_rule",
        "request_human_review",
    }
)


@dataclass(frozen=True, slots=True)
class Limits:
    """LLD §5.1, per run segment: node steps, tool calls, wall time. Core allows a run 500 calls and keeps
    the last 10 for its end, so a run that reaches the limit can still say so."""

    max_steps: int = 200
    max_tool_calls: int = 490
    segment_seconds: float = 30 * 60
    max_evidence_per_requirement: int = 5
    review_confidence: float = 0.7


# One bound for every list in graph state (requirement batch, proposals, escalations): a version with
# more requirements resolved as applicable ends the run as failed with TOO_MANY_REQUIREMENTS before
# anything is proposed. (Core's 500 calls per run also bound a Phase 1 run well below this.)
MAX_REQUIREMENTS = 1000


class RunStoppedError(Exception):
    """Ends the segment: ``cancelled``, ``limit`` (interrupted), ``token`` (wait for Core), ``failed``
    (the manager reports ``complete_run(failed)``), ``failed_reported`` (the graph already did) or
    ``stopped`` (Core stopped the segment or the service is shutting down: the thread stays open
    and resumable, nothing is reported; ADR-0003 amendment 2)."""

    def __init__(self, kind: str, code: str) -> None:
        super().__init__(f"{kind}:{code}")
        self.kind = kind
        self.code = code


class BoundTools:
    """The tool client bound to one execution (ADR-0003 amendment 2): every call carries the
    execution's segment and stop flag, so an old execution can neither use a later segment's token
    nor call Core once stopped. Graph code cannot forget to pass them."""

    def __init__(self, client: CoreToolClient, segment: int, stop: threading.Event) -> None:
        self._client = client
        self._segment = segment
        self._stop = stop

    def call(
        self,
        thread_id: str,
        tool: str,
        arguments: BaseModel,
        output: type[_T],
        *,
        step: str,
        log: CallLog | None = None,
    ) -> Envelope[_T]:
        return self._client.call(
            thread_id, tool, arguments, output, step=step, log=log, segment=self._segment, stop=self._stop
        )

    def report(self, thread_id: str, arguments: RecordAiCallInput, *, step: str) -> None:
        """What a model call used: the one call that is also made by a stopped execution, still with
        its own segment's token only."""
        self._client.call(
            thread_id, "record_ai_call", arguments, AiCallRecorded, step=step, segment=self._segment
        )

    def call_raw(
        self, thread_id: str, tool: str, arguments: dict[str, Any], *, step: str, log: CallLog | None = None
    ) -> tuple[int, str]:
        return self._client.call_raw(
            thread_id, tool, arguments, step=step, log=log, segment=self._segment, stop=self._stop
        )


@dataclass
class RunContext:
    thread_id: str
    tenant_id: str
    assessment_version_id: str
    graph: str
    graph_version: str
    tools: CoreToolClient | BoundTools
    gateway: Gateway
    tokens: TokenStore
    limits: Limits = field(default_factory=Limits)
    cancel: threading.Event = field(default_factory=threading.Event)
    # Core's segment number of this execution and its stop flag (ADR-0003 amendment 2); 0 = unbound.
    segment: int = 0
    stop: threading.Event = field(default_factory=threading.Event)
    segment_started: float = field(default_factory=time.monotonic)
    log: CallLog = field(default_factory=CallLog)
    model_requests: list[tuple[str, str]] = field(default_factory=list)  # (tool, outcome code)
    segment_steps: int = 0

    def __post_init__(self) -> None:
        if self.segment and isinstance(self.tools, CoreToolClient):
            self.tools = BoundTools(self.tools, self.segment, self.stop)

    def __repr__(self) -> str:
        return f"RunContext(thread={self.thread_id}, graph={self.graph})"

    def token_tools(self) -> frozenset[str]:
        token = self.tokens.get(self.thread_id)
        return frozenset(token.claims.tools) if token is not None else frozenset()

    def check(self, steps: int) -> None:
        """Called at every node boundary."""
        self.check_stop()
        if self.cancel.is_set():
            raise RunStoppedError("cancelled", "CANCELLED")
        if steps >= self.limits.max_steps:
            raise RunStoppedError("limit", "STEP_LIMIT")
        if self.log.calls >= self.limits.max_tool_calls:
            raise RunStoppedError("limit", "TOOL_CALL_LIMIT")
        if time.monotonic() - self.segment_started > self.limits.segment_seconds:
            raise RunStoppedError("limit", "SEGMENT_TIME")

    def check_stop(self) -> None:
        """Before every node and every model call: a stopped execution ends its segment at once."""
        if self.stop.is_set():
            raise RunStoppedError("stopped", "STOPPED")

    def ask(
        self, task: str, parts: list[Part], output: type[_T], *, step: str, requirement_id: str | None
    ) -> GatewayResponse[_T]:
        """One model call, for a requirement or none. What it used is reported to Core whatever its outcome,
        also when this execution was stopped meanwhile: it cost money all the same."""
        self.check_stop()
        records: list[TraceRecord] = []
        try:
            return self.gateway.complete(
                GatewayRequest(
                    task_type=task,
                    parts=tuple(parts),
                    thread_id=self.thread_id,
                    tenant_id=self.tenant_id,
                    assessment_version_id=self.assessment_version_id,
                ),
                output,
                stop=self.stop,
                observe=records.append,
            )
        finally:
            for record in records:
                self._report(record, step, requirement_id)

    def _report(self, record: TraceRecord, step: str, requirement_id: str | None) -> None:
        report = RecordAiCallInput(
            requirementId=requirement_id,
            task=record.task_type,
            model=record.model,
            modelVersion=record.model_version,
            promptVersion=record.prompt_version,
            promptDigest=record.prompt_digest,
            tokensIn=record.usage_in,
            tokensOut=record.usage_out,
            costMicros=record.cost_micros,
            attempts=record.attempts,
            withheldUnits=record.withheld_units,
            latencyMs=record.latency_ms,
            outcome=record.outcome,
        )
        # A step done again after a crash is another model call: its own key per segment.
        step = f"{step}|call|{self.segment}"
        try:
            if isinstance(self.tools, BoundTools):
                self.tools.report(self.thread_id, report, step=step)
            else:
                self.tools.call(self.thread_id, "record_ai_call", report, AiCallRecorded, step=step)
        except ToolRefusedError as e:
            _LOG.warning("a model call was not recorded by Core: %s", e.code)
        except ToolError as e:
            # A stopped execution ends as stopped, whether or not its last report arrived.
            if not self.stop.is_set():
                raise
            _LOG.warning("the last model call of a stopped run was not recorded: %s", type(e).__name__)

    def forward_model_requests(
        self, requests: list[ToolRequest], step: str, subject: str, shown: frozenset[str]
    ) -> None:
        """Model-requested calls, after local checks: the tool is allowlisted and in the token; the
        arguments match the tool's typed input; every id is one the model was shown in this step;
        an escalation is built here (current requirement, fixed reason), never from model text.
        Core still decides; results are not returned to the model."""
        allowed = self.token_tools() & MODEL_REQUESTABLE
        for i, request in enumerate(requests):
            if request.tool not in allowed:
                self.model_requests.append((request.tool, "LOCAL_TOOL_NOT_PERMITTED"))
                continue
            try:
                arguments = model_arguments(request, subject, shown)
            except LocalRefusalError as e:
                self.model_requests.append((request.tool, e.code))
                continue
            try:
                status, code = self.tools.call_raw(
                    self.thread_id, request.tool, arguments, step=f"{step}|model|{i}", log=self.log
                )
            except ToolRefusedError as e:  # local refusals (size, name)
                status, code = e.status, e.code
            self.model_requests.append((request.tool, code or f"OK_{status}"))


def stop_on_run_refusal(e: ToolRefusedError) -> None:
    """Refusals that concern the run, not the requirement, end the segment without advancing the
    cursor: the requirement is processed again when Core resumes the run."""
    if e.status == 401:
        raise RunStoppedError("token", "TOKEN_REFUSED") from None
    if e.code == "QUOTA_EXCEEDED":
        raise RunStoppedError("limit", "CORE_QUOTA") from None
    if e.code == "FORBIDDEN":
        raise RunStoppedError("limit", "RUN_NOT_ACTIVE") from None


class LocalRefusalError(Exception):
    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


MODEL_REVIEW_REASON = "The model asked for human review of this requirement."
_INPUTS: dict[str, type[BaseModel]] = {
    "get_requirement": GetRequirementInput,
    "get_applicable_requirements": GetApplicableRequirementsInput,
    "get_evidence": GetEvidenceInput,
    "validate_compliance_rule": ValidateComplianceRuleInput,
}
_ID_FIELDS = ("evidenceId", "requirementId", "packId")


def model_arguments(request: ToolRequest, subject: str, shown: frozenset[str]) -> dict[str, Any]:
    """The arguments actually sent for a model-requested call, or a local refusal code."""
    if request.tool == "request_human_review":
        if request.arguments.get("subjectRef", subject) != subject:
            raise LocalRefusalError("LOCAL_SUBJECT_NOT_CURRENT")
        return {"subjectRef": subject, "reason": MODEL_REVIEW_REASON}
    model = _INPUTS.get(request.tool)
    if model is None:
        raise LocalRefusalError("LOCAL_TOOL_NOT_PERMITTED")
    try:
        typed = model.model_validate(request.arguments)
    except ValidationError:
        raise LocalRefusalError("LOCAL_INVALID_ARGUMENTS") from None
    arguments = typed.model_dump(mode="json", exclude_none=True)
    for name in _ID_FIELDS:
        if name in arguments and arguments[name] not in shown:
            raise LocalRefusalError("LOCAL_ID_NOT_SHOWN")
    return arguments


class Counters(TypedDict):
    steps: int
    toolCalls: int
    tokensUsed: int


class Cursor(TypedDict, total=False):
    phase: str
    requirementBatch: list[str]
    position: int


class GraphState(TypedDict, total=False):
    """LLD §5.2: references only. No chat text, evidence, model output or tokens."""

    threadId: str
    requirementId: str  # verification subject, bound by Core at run start
    assessmentVersionId: str
    graphVersion: str
    packId: str
    inputRequirements: list[str]  # run input: the part of the standard this run is for; absent: all
    inputEvidence: list[str]  # evidence ids from the run input (identifiers only)
    truncatedEvidence: list[str]  # run input: requirements whose evidence Core had to cut
    truncationOverflow: bool  # run input: the cut list did not fit; later requirements count as cut
    cut: list[str]  # batch requirements escalated without a proposal (evidence incomplete)
    cursor: Cursor
    evidenceIndex: dict[str, list[str]]  # requirement id -> evidence ids
    proposals: list[str]
    escalations: list[str]
    unescalated: list[str]  # needed review, but Core did not accept the request (reported)
    totals: dict[str, int]
    counters: Counters
    lastError: dict[str, str] | None
    outcome: str


_ENUMS = frozenset(
    {
        "plan",
        "read",
        "ask",
        "validate",
        "review",
        "verify",
        "components",
        "done",
        "completed",
        "interrupted",
        "failed",
        "cancelled",
    }
)


class StateNotIdentifiersError(ValueError):
    pass


def _check_value(value: Any, depth: int = 0) -> None:
    if depth > 4:
        raise StateNotIdentifiersError("state too deep")
    if value is None or isinstance(value, bool | int):
        return
    if isinstance(value, str):
        if not (ids.is_identifier(value) or value in _ENUMS or ids.UUID.fullmatch(value)):
            raise StateNotIdentifiersError("state holds a value that is not an identifier")
        return
    if isinstance(value, list):
        if len(value) > MAX_REQUIREMENTS:
            raise StateNotIdentifiersError("state list too long")
        for item in value:
            _check_value(item, depth + 1)
        return
    if isinstance(value, Mapping):
        for key, item in value.items():
            _check_value(key, depth + 1)
            _check_value(item, depth + 1)
        return
    raise StateNotIdentifiersError("state holds a value of a type that is not allowed")


def check_state(update: Mapping[str, Any]) -> Mapping[str, Any]:
    for key in update:
        if key not in GraphState.__annotations__:
            raise StateNotIdentifiersError("unknown state key")
    _check_value(dict(update))
    return update


def counters(state: GraphState, ctx: RunContext) -> Counters:
    current = state.get("counters") or Counters(steps=0, toolCalls=0, tokensUsed=0)
    return Counters(
        steps=current["steps"] + 1, toolCalls=ctx.log.calls, tokensUsed=ctx.gateway.used(ctx.thread_id)
    )


def boundary(ctx: RunContext) -> None:
    """Every node starts here: cancel and the segment limits are checked at node boundaries."""
    ctx.check(ctx.segment_steps)
    ctx.segment_steps += 1


Node = Callable[..., Mapping[str, Any]]
