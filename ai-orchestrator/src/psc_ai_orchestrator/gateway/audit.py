"""Payload audit hook and trace sink.

* :class:`PayloadAudit` receives every :class:`AdapterRequest` exactly as an adapter would send it,
  after DLP. Tests use it to prove what reaches a model (gates #15 and #17). Production wires a no-op
  until the encrypted LLM trace store in Core exists (deferred; ADR-0004 amendment).
* :class:`TraceSink` records one identifiers-only line per call: task, prompt version and digest,
  model, usage, outcome and latency. Never prompt text, model output or tenant content.
"""

from __future__ import annotations

import threading
from collections import deque
from dataclasses import dataclass
from typing import Protocol

from psc_ai_orchestrator.gateway.types import AdapterRequest


@dataclass(frozen=True, slots=True)
class AuditedPayload:
    thread_id: str
    tenant_id: str
    task_type: str
    attempt: int
    request: AdapterRequest


class PayloadAudit(Protocol):
    def __call__(self, payload: AuditedPayload) -> None: ...


def no_audit(payload: AuditedPayload) -> None:
    """Production default: nothing is retained."""


@dataclass(frozen=True, slots=True)
class TraceRecord:
    thread_id: str
    assessment_version_id: str
    task_type: str
    prompt_version: str
    prompt_digest: str
    model: str
    model_version: str
    usage_in: int
    usage_out: int
    attempts: int
    outcome: str
    latency_ms: int
    withheld_units: int
    cost_micros: int = 0


class TraceSink:
    """Bounded in-memory sink of identifiers-only trace records."""

    def __init__(self, capacity: int = 10_000) -> None:
        self._lock = threading.Lock()
        self._records: deque[TraceRecord] = deque(maxlen=capacity)

    def record(self, record: TraceRecord) -> None:
        with self._lock:
            self._records.append(record)

    def records(self) -> list[TraceRecord]:
        with self._lock:
            return list(self._records)
