"""Per-run and per-assessment token budgets (ADR-0004; LLD §5.1 token budget).

In-process counters for 1.6b; the shared counter store and fair share (ADR-0026) come later. A call
is refused when its worst case (estimated input plus ``max_tokens``) would exceed either budget.
"""

from __future__ import annotations

import threading
from dataclasses import dataclass


@dataclass(frozen=True, slots=True)
class Budgets:
    per_run_tokens: int = 200_000
    per_assessment_tokens: int = 2_000_000


class BudgetLedger:
    """Reserve the worst case atomically before a call, then settle it with the actual use."""

    def __init__(self, budgets: Budgets) -> None:
        self._budgets = budgets
        self._lock = threading.Lock()
        self._runs: dict[str, int] = {}
        self._assessments: dict[str, int] = {}

    def reserve(self, thread_id: str, assessment_version_id: str, worst_case: int) -> bool:
        """Atomically reserves ``worst_case`` tokens against both budgets, or nothing."""
        if worst_case < 0:
            raise ValueError("a reservation cannot be negative")
        with self._lock:
            run = self._runs.get(thread_id, 0) + worst_case
            assessment = self._assessments.get(assessment_version_id, 0) + worst_case
            if run > self._budgets.per_run_tokens or assessment > self._budgets.per_assessment_tokens:
                return False
            self._runs[thread_id] = run
            self._assessments[assessment_version_id] = assessment
            return True

    def settle(self, thread_id: str, assessment_version_id: str, reserved: int, actual: int) -> None:
        """Replaces a reservation by the actual use (which may exceed it: never less is charged)."""
        delta = max(0, actual) - reserved
        with self._lock:
            self._runs[thread_id] = self._runs.get(thread_id, 0) + delta
            self._assessments[assessment_version_id] = self._assessments.get(assessment_version_id, 0) + delta

    def used(self, thread_id: str) -> int:
        with self._lock:
            return self._runs.get(thread_id, 0)
