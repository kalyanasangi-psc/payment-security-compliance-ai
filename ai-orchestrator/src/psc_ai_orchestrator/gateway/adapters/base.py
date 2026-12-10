"""The adapter interface every model provider implements (ADR-0004)."""

from __future__ import annotations

from typing import Protocol

from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse


class ModelAdapter(Protocol):
    @property
    def model_id(self) -> str: ...

    def invoke(self, request: AdapterRequest) -> AdapterResponse:
        """Sends one request. Raises ``AdapterUnavailableError`` on timeout or throttling."""
        ...
