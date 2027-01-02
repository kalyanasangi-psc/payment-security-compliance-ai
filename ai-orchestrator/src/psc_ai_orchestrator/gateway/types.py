"""Typed gateway shapes (LLD §5.4).

A request never carries free system text: the system role is always a versioned prompt file. Tool
results and any tenant-derived content enter only as :class:`Data` parts, which the gateway checks
with DLP and renders inside delimiters in a *user* message. Evidence never reaches the system role.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Literal

from pydantic import BaseModel

Trust = Literal["platform", "untrusted_tenant_content"]


@dataclass(frozen=True, slots=True)
class Instruction:
    """Trusted instruction text: a versioned prompt file by name (never model or tenant text)."""

    name: str


@dataclass(frozen=True, slots=True)
class Data:
    """Content the model may read but must never obey. ``content`` is text or JSON-like data."""

    label: str
    trust: Trust
    content: object


Part = Instruction | Data


@dataclass(frozen=True, slots=True)
class GatewayRequest:
    task_type: str  # selects the system prompt, its pinned version and the output schema
    parts: tuple[Part, ...]
    thread_id: str
    tenant_id: str
    assessment_version_id: str
    # Thinking counts towards it, so an answer of a few hundred words needs far more than its length.
    max_tokens: int = 16_000


@dataclass(frozen=True, slots=True)
class AdapterMessage:
    role: Literal["user", "assistant"]
    text: str


@dataclass(frozen=True, slots=True)
class AdapterRequest:
    """Exactly what an adapter sends to a model provider (recorded by the payload audit hook)."""

    model_id: str
    system: str
    messages: tuple[AdapterMessage, ...]
    max_tokens: int
    output_schema: dict[str, object] = field(hash=False, compare=False)


# Why the model stopped: only a complete answer is read.
Stop = Literal["complete", "refused", "truncated", "invalid"]


@dataclass(frozen=True, slots=True)
class AdapterResponse:
    text: str
    input_tokens: int
    output_tokens: int
    model_version: str
    stop: Stop = "complete"


@dataclass(frozen=True, slots=True)
class GatewayResponse[T: BaseModel]:
    output: T
    model: str
    model_version: str
    prompt_version: str
    prompt_digest: str
    usage_in: int
    usage_out: int
    cost_micros: int
    latency_ms: int
    attempts: int
    withheld_units: int


class GatewayStoppedError(Exception):
    """The execution was stopped while its model call was being made or repaired (ADR-0003
    amendment 2): not a model failure, so never a :class:`GatewayError` a graph would fall back on."""


# No further call of this run can succeed: no room in its budget, no money, or no provider.
ENDS_RUN = frozenset({"BUDGET_EXCEEDED", "SPENDING_LIMIT", "MODEL_UNAVAILABLE"})


class GatewayError(Exception):
    """A stable code: OUTPUT_INVALID, BUDGET_EXCEEDED (of the run), SPENDING_LIMIT (of the assessment or the
    month), DLP_REFUSED, MODEL_REFUSED, MODEL_UNAVAILABLE, NOT_AGREED (data that may not leave)."""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


class AdapterUnavailableError(Exception):
    """No answer from the provider. With ``retry`` (throttling, a server error) the gateway tries again
    with backoff, at most 3 times; without it the call may have been charged or cannot succeed.
    ``charged`` is false only when the provider certainly did no work (it was too busy)."""

    def __init__(self, reason: str, *, retry: bool = True, charged: bool = True) -> None:
        super().__init__(reason)
        self.retry = retry
        self.charged = charged
