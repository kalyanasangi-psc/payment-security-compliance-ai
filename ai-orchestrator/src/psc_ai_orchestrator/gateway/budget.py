"""Token budgets per run and per assessment, and the monthly spending limit (ADR-0004; LLD §5.1).

A call is refused when its worst case (estimated input plus ``max_tokens``) would exceed any of them.
With a :class:`SpendFile` the assessment counter and the money survive a restart and are shared with
the other programs of this machine; without one (simulated model) the counters are in memory. The
shared store of a deployed platform (ADR-0026) comes later.
"""

from __future__ import annotations

import threading
from dataclasses import dataclass

from psc_ai_orchestrator.gateway.spend import Reservation, SpendFile


@dataclass(frozen=True, slots=True)
class Budgets:
    per_run_tokens: int = 200_000
    per_assessment_tokens: int = 2_000_000


@dataclass(frozen=True, slots=True)
class Reserved:
    """What a call has reserved; settled once."""

    thread_id: str
    assessment_version_id: str
    tokens: int
    spend: Reservation | None


class BudgetLedger:
    """Reserve the worst case atomically before a call, then settle it with the actual use."""

    def __init__(self, budgets: Budgets, spend: SpendFile | None = None) -> None:
        self._budgets = budgets
        self._spend = spend
        self._lock = threading.Lock()
        self._runs: dict[str, int] = {}
        self._assessments: dict[str, int] = {}

    def reserve(
        self, thread_id: str, assessment_version_id: str, tokens: int, micros: int = 0
    ) -> Reserved | None:
        """Atomically reserves against every budget, or nothing."""
        if tokens < 0 or micros < 0:
            raise ValueError("a reservation cannot be negative")
        with self._lock:
            run = self._runs.get(thread_id, 0) + tokens
            assessment = self._assessments.get(assessment_version_id, 0) + tokens
            if run > self._budgets.per_run_tokens or assessment > self._budgets.per_assessment_tokens:
                return None
            spend = None
            if self._spend is not None:
                spend = self._spend.reserve(
                    assessment_version_id, tokens, micros, self._budgets.per_assessment_tokens
                )
                if spend is None:
                    return None
            self._runs[thread_id] = run
            self._assessments[assessment_version_id] = assessment
            return Reserved(thread_id, assessment_version_id, tokens, spend)

    def settle(self, reserved: Reserved, tokens: int, micros: int = 0) -> None:
        """Replaces a reservation by the actual use (which may exceed it: never less is charged)."""
        delta = max(0, tokens) - reserved.tokens
        with self._lock:
            run, assessment = reserved.thread_id, reserved.assessment_version_id
            self._runs[run] = self._runs.get(run, 0) + delta
            self._assessments[assessment] = self._assessments.get(assessment, 0) + delta
            if self._spend is not None and reserved.spend is not None:
                self._spend.settle(reserved.spend, tokens, micros)

    def run_full(self, thread_id: str, tokens: int) -> bool:
        """Whether the run's own budget has no room, rather than the assessment's or the month's."""
        return self.used(thread_id) + tokens > self._budgets.per_run_tokens

    def used(self, thread_id: str) -> int:
        with self._lock:
            return self._runs.get(thread_id, 0)
