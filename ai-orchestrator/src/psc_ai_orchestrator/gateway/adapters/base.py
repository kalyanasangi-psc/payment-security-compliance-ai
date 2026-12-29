"""The adapter interface every model provider implements (ADR-0004)."""

from __future__ import annotations

from typing import Protocol

from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse


class ModelAdapter(Protocol):
    @property
    def model_id(self) -> str: ...

    def cost_micros(self, input_tokens: int, output_tokens: int) -> int:
        """What a call costs, in millionths of a dollar."""
        ...

    def invoke(self, request: AdapterRequest) -> AdapterResponse:
        """Sends one request. Raises ``AdapterUnavailableError`` on timeout or throttling."""
        ...
