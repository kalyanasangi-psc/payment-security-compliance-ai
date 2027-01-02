"""``Gateway.complete(GatewayRequest) -> GatewayResponse`` (ADR-0004, LLD §5.4).

Order of every call: budget check, system prompt from a pinned file, data units through DLP and
delimiting (:mod:`render`), a final DLP pass over each message, the payload audit hook, the adapter
(with bounded retries on throttling), strict JSON and schema validation with two repair attempts,
then ``OUTPUT_INVALID``. Model output is returned as typed data; it is never executed and never
becomes instructions for a later call.
"""

from __future__ import annotations

import logging
import threading
import time
from collections.abc import Callable
from typing import TypeVar

from psc_dlp import scan_text
from pydantic import BaseModel, ValidationError

from psc_ai_orchestrator import jsonutil
from psc_ai_orchestrator.gateway.adapters.base import ModelAdapter
from psc_ai_orchestrator.gateway.audit import AuditedPayload, PayloadAudit, TraceRecord, TraceSink, no_audit
from psc_ai_orchestrator.gateway.budget import BudgetLedger, Reserved
from psc_ai_orchestrator.gateway.names import ShortNames, named_schema
from psc_ai_orchestrator.gateway.prompts import PromptRegistry
from psc_ai_orchestrator.gateway.render import render_parts
from psc_ai_orchestrator.gateway.schemas import TASK_SCHEMAS
from psc_ai_orchestrator.gateway.spend import SpendFileError
from psc_ai_orchestrator.gateway.types import (
    AdapterMessage,
    AdapterRequest,
    AdapterUnavailableError,
    Data,
    GatewayError,
    GatewayRequest,
    GatewayResponse,
    GatewayStoppedError,
)

_LOG = logging.getLogger(__name__)
T = TypeVar("T", bound=BaseModel)

REPAIR_ATTEMPTS = 2
# The data agreed for an outside provider (ADR-0004 amendment 2). Everything else stays here: guidance of a
# pack, the evidence plan and the numbers and gaps of a report. A new label needs the owner's approval first.
AGREED_OUTSIDE = frozenset(
    {
        "requirement",
        "today",
        "evidence",
        "rule_results",
        "requirement_status",
        "questions",
        "known_facts",
        "chat_message",
        "proposal",
        "confirmed_facts",
    }
)
UNAVAILABLE_ATTEMPTS = 3


def _estimate(texts: list[str]) -> int:
    """Deliberately high: identifiers, digits and other scripts take more tokens than prose."""
    return sum(len(t.encode()) for t in texts) // 2 + 1


def _clean_message(text: str) -> str:
    """Final DLP pass over a whole message: rejected refuses the call; redaction is applied."""
    result = scan_text(text)
    if result.outcome == "rejected":
        raise GatewayError("DLP_REFUSED")
    return str(result.content)


class Gateway:
    def __init__(
        self,
        adapter: ModelAdapter,
        prompts: PromptRegistry,
        ledger: BudgetLedger,
        *,
        audit: PayloadAudit = no_audit,
        trace: TraceSink | None = None,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self._adapter = adapter
        self._prompts = prompts
        self._ledger = ledger
        self._audit = audit
        self._trace = trace or TraceSink()
        self._sleep = sleep

    @property
    def stays_here(self) -> bool:
        """Whether what the model reads stays on this machine (the simulated model). Guidance of a pack
        is not among the data agreed for an outside provider, so it is kept back from every other."""
        return getattr(self._adapter, "stays_here", False) is True

    @property
    def trace(self) -> TraceSink:
        return self._trace

    def used(self, thread_id: str) -> int:
        """Tokens used by the run so far (its budget counter)."""
        return self._ledger.used(thread_id)

    def complete(
        self,
        request: GatewayRequest,
        output: type[T],
        *,
        stop: threading.Event | None = None,
        observe: Callable[[TraceRecord], None] | None = None,
    ) -> GatewayResponse[T]:
        """``observe`` receives the record of the call, whatever its outcome. ``stop`` is the calling
        execution's stop flag (ADR-0003 amendment 2): checked before every attempt, repair and retry, so
        a stopped execution spends no further model budget."""
        if TASK_SCHEMAS.get(request.task_type) is not output:
            raise GatewayError("OUTPUT_INVALID")
        if not self.stays_here and any(
            isinstance(p, Data) and p.label not in AGREED_OUTSIDE for p in request.parts
        ):
            self._refused(request, observe)
            raise GatewayError("NOT_AGREED")
        started = time.monotonic()
        system_prompt = self._prompts.system(request.task_type)
        if scan_text(system_prompt.text).outcome != "clean":
            raise GatewayError("DLP_REFUSED")
        names = ShortNames()
        rendered = render_parts(names.hide(request.parts), self._prompts)
        messages = [AdapterMessage("user", _clean_message(rendered.text))]
        schema = named_schema(output.model_json_schema())
        usage_in = usage_out = cost = attempts = 0
        model_version = ""
        outcome = "OUTPUT_INVALID"
        try:
            for attempt in range(1 + REPAIR_ATTEMPTS):
                if stop is not None and stop.is_set():
                    outcome = "STOPPED"
                    raise GatewayStoppedError("STOPPED")
                estimate_in = _estimate([system_prompt.text, *(m.text for m in messages)])
                worst = estimate_in + request.max_tokens
                worst_cost = self._adapter.cost_micros(estimate_in, request.max_tokens)
                attempts = attempt + 1
                adapter_request = AdapterRequest(
                    model_id=self._adapter.model_id,
                    system=system_prompt.text,
                    messages=tuple(messages),
                    max_tokens=request.max_tokens,
                    output_schema=schema,
                )
                self._audit(
                    AuditedPayload(
                        request.thread_id, request.tenant_id, request.task_type, attempt, adapter_request
                    )
                )
                for again in range(UNAVAILABLE_ATTEMPTS):
                    if again:
                        self._sleep(0.5 * (2 ** (again - 1)))
                        if stop is not None and stop.is_set():
                            outcome = "STOPPED"
                            raise GatewayStoppedError("STOPPED")
                    # Every request to the provider has a reservation of its own.
                    reserved = self._reserve(request, worst, worst_cost)
                    try:
                        response = self._adapter.invoke(adapter_request)
                        break
                    except AdapterUnavailableError as e:
                        _LOG.warning("model unavailable (attempt %d)", again + 1)
                        if e.charged:  # perhaps: the reservation stands
                            usage_in += estimate_in
                            usage_out += request.max_tokens
                            cost += worst_cost
                        else:
                            self._ledger.settle(reserved, 0, 0)
                        if not e.retry:
                            raise GatewayError("MODEL_UNAVAILABLE") from None
                else:
                    raise GatewayError("MODEL_UNAVAILABLE")
                model_version = response.model_version
                # Missing usage counts as our own estimate, which is high.
                used_in = response.input_tokens or estimate_in
                used_out = max(response.output_tokens, len(response.text) // 4 + 1)
                used_cost = self._adapter.cost_micros(used_in, used_out)
                usage_in += used_in
                usage_out += used_out
                cost += used_cost
                self._ledger.settle(reserved, used_in + used_out, used_cost)
                if response.stop == "refused":
                    raise GatewayError("MODEL_REFUSED")
                if response.stop == "truncated":
                    raise GatewayError("OUTPUT_INVALID")  # a second try would be cut off as well
                problems = (
                    self._problems(response.text, output, names)
                    if response.stop == "complete"
                    else "incomplete"
                )
                if isinstance(problems, BaseModel):
                    outcome = "ok"
                    return GatewayResponse(
                        output=problems,
                        model=self._adapter.model_id,
                        model_version=model_version,
                        prompt_version=system_prompt.ref,
                        prompt_digest=system_prompt.digest,
                        usage_in=usage_in,
                        usage_out=usage_out,
                        cost_micros=cost,
                        latency_ms=int((time.monotonic() - started) * 1000),
                        attempts=attempt + 1,
                        withheld_units=rendered.withheld,
                    )
                # Repair: the trusted repair instruction plus error *types* only. The previous answer
                # is not echoed back (it may carry injected or prohibited text).
                repair = self._prompts.instruction("repair").text.strip()
                messages.append(AdapterMessage("user", _clean_message(f"{repair}\nProblems: {problems}")))
            raise GatewayError("OUTPUT_INVALID")
        except GatewayError as e:
            outcome = e.code
            raise
        finally:
            record = TraceRecord(
                thread_id=request.thread_id,
                assessment_version_id=request.assessment_version_id,
                task_type=request.task_type,
                prompt_version=system_prompt.ref,
                prompt_digest=system_prompt.digest,
                model=self._adapter.model_id,
                model_version=model_version,
                usage_in=usage_in,
                usage_out=usage_out,
                attempts=attempts,
                outcome=outcome,
                latency_ms=int((time.monotonic() - started) * 1000),
                withheld_units=rendered.withheld,
                cost_micros=cost,
            )
            self._trace.record(record)
            if observe is not None:
                observe(record)

    def _refused(self, request: GatewayRequest, observe: Callable[[TraceRecord], None] | None) -> None:
        """Data that is not agreed: nothing left, and the attempt is on record."""
        kept = sorted({p.label for p in request.parts if isinstance(p, Data)} - AGREED_OUTSIDE)
        _LOG.warning("not sent to an outside model: %s", ", ".join(kept))
        prompt = self._prompts.system(request.task_type)
        record = TraceRecord(
            thread_id=request.thread_id,
            assessment_version_id=request.assessment_version_id,
            task_type=request.task_type,
            prompt_version=prompt.ref,
            prompt_digest=prompt.digest,
            model=self._adapter.model_id,
            model_version="",
            usage_in=0,
            usage_out=0,
            attempts=0,
            outcome="NOT_AGREED",
            latency_ms=0,
            withheld_units=0,
            cost_micros=0,
        )
        self._trace.record(record)
        if observe is not None:
            observe(record)

    def _reserve(self, request: GatewayRequest, tokens: int, micros: int) -> Reserved:
        try:
            reserved = self._ledger.reserve(request.thread_id, request.assessment_version_id, tokens, micros)
        except (OSError, SpendFileError) as e:
            _LOG.error("no model call without the spending file: %s", type(e).__name__)
            reserved = None
        if reserved is None:
            full = self._ledger.run_full(request.thread_id, tokens)
            raise GatewayError("BUDGET_EXCEEDED" if full else "SPENDING_LIMIT")
        return reserved

    @staticmethod
    def _problems(text: str, output: type[T], names: ShortNames) -> T | str:
        try:
            data = jsonutil.loads(text.strip())
        except jsonutil.StrictJsonError:
            return "not_strict_json"
        try:
            return output.model_validate(names.restore(data))
        except ValidationError as e:
            kinds = sorted({str(err.get("type", "invalid")) for err in e.errors()})
            return ", ".join(k for k in kinds if k.replace("_", "").isalnum())[:300] or "invalid"
