"""Claude through Anthropic's API, for the ``local`` and ``test`` profiles only (ADR-0004 amendment 2).

Synthetic data only: requests are processed worldwide and kept by the provider for up to 30 days. The
configuration refuses this adapter in production, and so does the server.

* Only this class talks to the provider, at a fixed address. Settings of the environment
  (``ANTHROPIC_*``: another address, extra headers, request logging) are removed first.
* The model is one of ``PRICES``; nothing else can be paid for, and there is no fallback model.
* The answer must follow the task's schema (structured outputs). Free-form tool requests cannot be
  written as such a schema and are left out; the gateway still validates every answer itself.
* One attempt per call with a deadline. The SDK does not retry on its own: the gateway decides, because
  a repeated call may be paid twice.
"""

from __future__ import annotations

import logging
import os
from copy import deepcopy
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse, AdapterUnavailableError, Stop

_LOG = logging.getLogger(__name__)
BASE_URL = "https://api.anthropic.com"
TIMEOUT_SECONDS = 300.0
EFFORT = "medium"


@dataclass(frozen=True, slots=True)
class Price:
    """Millionths of a dollar per token (the same number as dollars per million tokens)."""

    input: int
    output: int


# claude.com/pricing, read 2026-12-29.
PRICES: dict[str, Price] = {"claude-opus-5-5": Price(4, 20)}

_STOPS: dict[str, Stop] = {
    "end_turn": "complete",
    "refusal": "refused",
    "max_tokens": "truncated",
    "model_context_window_exceeded": "truncated",
}


def wire_schema(schema: dict[str, object]) -> dict[str, Any]:
    """The task's schema as the provider accepts it: every member named, without ``toolRequests``."""
    from anthropic import transform_schema

    out: dict[str, Any] = deepcopy(schema)
    out.get("properties", {}).pop("toolRequests", None)
    out.get("$defs", {}).pop("ToolRequest", None)
    for part in (out, *out.get("$defs", {}).values()):
        if "properties" in part:
            part["required"] = list(part["properties"])
            for member in part["properties"].values():
                member.pop("default", None)
    return transform_schema(out)


class AnthropicApi:
    def __init__(self, model_id: str, key_file: Path, *, client: Any = None) -> None:
        if model_id not in PRICES:
            raise ValueError("a model without a known price is not used")
        self._model_id = model_id
        if client is None:
            for name in [n for n in os.environ if n.startswith("ANTHROPIC_")]:
                del os.environ[name]
            import anthropic

            client = anthropic.Anthropic(
                api_key=key_file.read_text("utf-8").strip(),
                base_url=BASE_URL,
                timeout=anthropic.Timeout(TIMEOUT_SECONDS, connect=10.0),
                max_retries=0,
                open_telemetry=False,
                http_client=anthropic.DefaultHttpxClient(
                    follow_redirects=False,
                    trust_env=False,  # no proxy or certificates named by the environment
                ),
            )
        self._client = client

    @property
    def model_id(self) -> str:
        return self._model_id

    def cost_micros(self, input_tokens: int, output_tokens: int) -> int:
        price = PRICES[self._model_id]
        return input_tokens * price.input + output_tokens * price.output

    def invoke(self, request: AdapterRequest) -> AdapterResponse:
        import anthropic

        try:
            answer = self._client.messages.create(
                model=self._model_id,
                system=request.system,
                messages=[{"role": m.role, "content": m.text} for m in request.messages],
                max_tokens=request.max_tokens,
                output_config={
                    "effort": EFFORT,
                    "format": {"type": "json_schema", "schema": wire_schema(request.output_schema)},
                },
            )
        except anthropic.APITimeoutError:
            # The provider may have finished and charged it: not repeated.
            raise AdapterUnavailableError("timeout", retry=False) from None
        except anthropic.APIStatusError as e:
            _LOG.warning("model call refused: %s (%d)", type(e).__name__, e.status_code)
            retry = e.status_code in (408, 409, 429) or e.status_code >= 500
            raise AdapterUnavailableError(
                f"status {e.status_code}", retry=retry, charged=e.status_code not in (429, 529)
            ) from None
        except anthropic.APIConnectionError:
            raise AdapterUnavailableError("connection", retry=False) from None
        except anthropic.AnthropicError as e:
            _LOG.warning("model answer unreadable: %s", type(e).__name__)
            raise AdapterUnavailableError("unreadable", retry=False) from None
        usage = answer.usage
        read = (usage.cache_creation_input_tokens or 0) + (usage.cache_read_input_tokens or 0)
        return AdapterResponse(
            text="".join(b.text for b in answer.content if b.type == "text"),
            input_tokens=max(0, usage.input_tokens + read),
            output_tokens=max(0, usage.output_tokens),
            model_version=answer.model,
            stop=_STOPS.get(answer.stop_reason or "", "invalid"),
        )
