"""Core tool client (INTERNAL_TOOL_CONTRACTS.md §1, §4; ADR-0018 revs 3-4, amendment 1).

Every call carries:

* ``Authorization: Bearer <OBO token>`` from the in-memory :class:`TokenStore` (never anywhere else);
* ``X-Run-Thread-Id``, which Core checks against the token's thread;
* ``Idempotency-Key``: a UUID derived from the thread and the *step* (node, subject, tool, ordinal),
  so a retried or re-executed step replays the same key and Core returns the original result
  instead of acting twice.

Tokens are refreshed through ``refresh_obo`` shortly before they expire; the refresh answer is
parsed and dropped, never stored or logged. A missing or refused token stops the run until Core
resumes it with a fresh one.

Answers keep Core's ``{trust, data}`` envelope; callers must treat ``untrusted_tenant_content`` (and,
for the model, every tool result) as data, never as instructions.
"""

from __future__ import annotations

import logging
import threading
import time
import uuid
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any, TypeVar

from cryptography.hazmat.primitives.asymmetric.ec import EllipticCurvePublicKey
from pydantic import BaseModel, ValidationError

from psc_ai_orchestrator import ids, jsonutil
from psc_ai_orchestrator.core.models import Envelope, Refreshed
from psc_ai_orchestrator.core.transport import RawResponse, Transport, TransportError
from psc_ai_orchestrator.tokens import OboToken, TokenError, TokenStore

_LOG = logging.getLogger(__name__)

MAX_REQUEST = 64 * 1024
_KEY_NAMESPACE = uuid.UUID("6f1d2c1e-4b0a-5d7e-9a35-3c1b2f0e8d41")
_RETRYABLE_STATUS = frozenset({408, 425, 502, 503, 504})
_REFRESH = "refresh_obo"

T = TypeVar("T", bound=BaseModel)


class ToolError(Exception):
    """Base class; messages carry codes and identifiers only."""


class TokenUnavailableError(ToolError):
    """No usable token for the thread (lost on restart, expired or refused): wait for Core."""


class CoreUnavailableError(ToolError):
    """Core could not be reached after bounded retries."""


class CoreProtocolError(ToolError):
    """Core's answer is outside the contract."""


class RunNotActiveError(ToolError):
    """The run's current segment is no longer this execution's (ADR-0003 amendment 2): Core answered
    403 ``RUN_NOT_ACTIVE`` (not running, an earlier segment's token, past the deadline), or locally the
    execution was stopped or its segment superseded. Deliberately not a :class:`ToolRefusedError`, so
    no call site can swallow it or escalate it as a refusal: it ends the segment."""

    def __init__(self, code: str, *, local: bool = False) -> None:
        super().__init__(code)
        self.code = code
        self.local = local


class ToolRefusedError(ToolError):
    """Core (or a local pre-check, ``local=True``) refused the call with a stable code."""

    def __init__(
        self, status: int, code: str, violations: tuple[str, ...] = (), *, local: bool = False
    ) -> None:
        super().__init__(f"{code} ({status})")
        self.status = status
        self.code = code
        self.violations = violations
        self.local = local


@dataclass
class CallLog:
    """Per-run record of tool calls (identifiers and codes only), for limits and the gates."""

    calls: int = 0
    refused: int = 0
    succeeded: list[tuple[str, str]] = field(default_factory=list)  # (tool, idempotency key)
    outcomes: list[tuple[str, int, str]] = field(default_factory=list)  # (tool, status, code)


def idempotency_key(thread_id: str, step: str) -> str:
    """Stable per step: the same thread and step always give the same key."""
    return str(uuid.uuid5(_KEY_NAMESPACE, f"{thread_id}|{step}"))


class CoreToolClient:
    def __init__(
        self,
        transport: Transport,
        tokens: TokenStore,
        *,
        attempts: int = 3,
        backoff_seconds: float = 0.5,
        refresh_margin_seconds: float = 120.0,
        sleep: Callable[[float], None] = time.sleep,
        clock: Callable[[], float] = time.time,
        verification_keys: list[EllipticCurvePublicKey] | None = None,
    ) -> None:
        self._keys = verification_keys
        self._transport = transport
        self._tokens = tokens
        self._attempts = max(1, attempts)
        self._backoff = backoff_seconds
        self._margin = refresh_margin_seconds
        self._sleep = sleep
        self._clock = clock
        self._locks_guard = threading.Lock()
        self._refresh_locks: dict[str, threading.Lock] = {}

    # ---------- Typed calls ----------

    def call(
        self,
        thread_id: str,
        tool: str,
        arguments: BaseModel,
        output: type[T],
        *,
        step: str,
        log: CallLog | None = None,
        segment: int | None = None,
        stop: threading.Event | None = None,
    ) -> Envelope[T]:
        """Calls ``tool`` with a validated input model and parses the envelope into ``output``.
        ``segment`` and ``stop`` bind the call to one execution (ADR-0003 amendment 2)."""
        body = arguments.model_dump(mode="json", exclude_none=True)
        status, data = self._send(thread_id, tool, body, step, log, segment, stop)
        try:
            return Envelope[output].model_validate(data)  # type: ignore[valid-type]
        except ValidationError:
            raise CoreProtocolError(f"{tool}: answer outside the contract") from None

    def call_raw(
        self,
        thread_id: str,
        tool: str,
        arguments: dict[str, Any],
        *,
        step: str,
        log: CallLog | None = None,
        segment: int | None = None,
        stop: threading.Event | None = None,
    ) -> tuple[int, str]:
        """A model-requested call, forwarded as is for Core to judge. Returns (status, code). A run
        that is not active is not swallowed (:class:`RunNotActiveError` propagates)."""
        try:
            status, _ = self._send(thread_id, tool, arguments, step, log, segment, stop)
            return status, ""
        except ToolRefusedError as e:
            return e.status, e.code

    # ---------- Transport ----------

    def _send(
        self,
        thread_id: str,
        tool: str,
        body: dict[str, Any],
        step: str,
        log: CallLog | None,
        segment: int | None = None,
        stop: threading.Event | None = None,
    ) -> tuple[int, Any]:
        ids.require_uuid(thread_id, "thread id")
        if stop is not None and stop.is_set():
            raise RunNotActiveError("STOPPED", local=True)
        if ids.TOOL.fullmatch(tool) is None or tool == _REFRESH:
            raise ToolRefusedError(400, "INVALID_TOOL_NAME", local=True)
        try:
            payload = jsonutil.dumps(body)
        except (TypeError, ValueError):
            raise ToolRefusedError(400, "INVALID_INPUT", local=True) from None
        if len(payload) > MAX_REQUEST:
            raise ToolRefusedError(413, "PAYLOAD_TOO_LARGE", local=True)
        key = idempotency_key(thread_id, f"{step}|{tool}")
        token = self._current_token(thread_id, segment)
        response = self._post_with_retries(f"/internal/tools/{tool}", thread_id, token, key, payload, stop)
        if log is not None:
            log.calls += 1
        try:
            data = self._answer(tool, response)
        except ToolRefusedError as e:
            if log is not None:
                log.refused += 1
                log.outcomes.append((tool, e.status, e.code))
            if e.status == 401:
                # Core refused the token (expired, revoked membership, wrong binding): stop using it,
                # unless Core has meanwhile sent a newer one.
                self._tokens.drop_if(thread_id, token)
            raise
        except RunNotActiveError:
            if log is not None:
                log.refused += 1
                log.outcomes.append((tool, response.status, "RUN_NOT_ACTIVE"))
            raise
        if log is not None:
            log.succeeded.append((tool, key))
            log.outcomes.append((tool, response.status, ""))
        return response.status, data

    def _post_with_retries(
        self,
        path: str,
        thread_id: str,
        token: OboToken,
        key: str,
        payload: bytes,
        stop: threading.Event | None = None,
    ) -> RawResponse:
        headers = {
            "Authorization": token.bearer(),
            "X-Run-Thread-Id": thread_id,
            "Idempotency-Key": key,
            "Content-Type": "application/json",
            "Accept": "application/json",
        }
        last = "unavailable"
        for attempt in range(self._attempts):
            if attempt:
                self._sleep(self._backoff * (2 ** (attempt - 1)))
                if stop is not None and stop.is_set():
                    raise RunNotActiveError("STOPPED", local=True)
            try:
                response = self._transport.post(path, headers, payload)
            except TransportError as e:
                last = str(e)
                continue
            if response.status in _RETRYABLE_STATUS or response.status >= 500:
                last = f"status {response.status}"
                continue
            return response
        raise CoreUnavailableError(f"core tool call failed: {last}")

    @staticmethod
    def _answer(tool: str, response: RawResponse) -> Any:
        try:
            body = jsonutil.loads(response.body) if response.body else None
        except jsonutil.StrictJsonError:
            body = None
        if response.status == 200:
            if not isinstance(body, dict):
                raise CoreProtocolError(f"{tool}: unreadable answer")
            return body
        code = body.get("code") if isinstance(body, dict) else None
        if not isinstance(code, str) or not code:
            raise CoreProtocolError(f"{tool}: status {response.status} without a problem code")
        if response.status == 403 and code == "RUN_NOT_ACTIVE":
            raise RunNotActiveError(code)
        if response.status == 409 and code == "IDEMPOTENCY_KEY_REUSED":
            stored = body.get("storedResult") if isinstance(body, dict) else None
            if isinstance(stored, dict):
                # This run's own committed call under the same key (a re-executed step whose model
                # text changed): the call was made; its stored result is the answer (ADR-0003 am. 2).
                return stored
        violations: tuple[str, ...] = ()
        raw = body.get("violations") if isinstance(body, dict) else None
        if isinstance(raw, list):
            violations = tuple(str(v.get("code")) for v in raw if isinstance(v, dict) and v.get("code"))
        raise ToolRefusedError(response.status, code, violations)

    # ---------- Tokens ----------

    def _current_token(self, thread_id: str, segment: int | None = None) -> OboToken:
        token = self._tokens.get(thread_id)
        if token is None:
            raise TokenUnavailableError("no token for the thread")
        if segment is not None and token.claims.segment != segment:
            # Core resumed the run: the stored token is the next segment's; this execution is old.
            # Checked before any refresh, so it never sends or drops that token (R2 review M1).
            raise RunNotActiveError("SEGMENT_SUPERSEDED", local=True)
        now = self._clock()
        if token.expires_within(self._margin, now):
            token = self._refresh(thread_id, token)
        if segment is not None and token.claims.segment != segment:
            raise RunNotActiveError("SEGMENT_SUPERSEDED", local=True)
        if token.expires_within(0, now):
            self._tokens.drop_if(thread_id, token)
            raise TokenUnavailableError("token expired")
        return token

    def _lock_for(self, thread_id: str) -> threading.Lock:
        """One refresh at a time per thread (runs refresh independently of each other)."""
        with self._locks_guard:
            return self._refresh_locks.setdefault(thread_id, threading.Lock())

    def _refresh(self, thread_id: str, token: OboToken) -> OboToken:
        """``refresh_obo``: a fresh token for the same run (never more tools). Never stored or logged
        beyond the in-memory map; on failure the current token is kept until it expires."""
        with self._lock_for(thread_id):
            current = self._tokens.get(thread_id)
            if current is not token and current is not None:
                return current  # refreshed meanwhile, or Core resumed with a new token
            headers = {
                "Authorization": token.bearer(),
                "X-Run-Thread-Id": thread_id,
                "Idempotency-Key": str(uuid.uuid4()),
                "Content-Type": "application/json",
                "Accept": "application/json",
            }
            try:
                response = self._transport.post(f"/internal/tools/{_REFRESH}", headers, b"{}")
            except TransportError:
                _LOG.warning("token refresh unreachable for thread %s", thread_id)
                return token
            if response.status != 200:
                _LOG.warning("token refresh refused for thread %s (status %s)", thread_id, response.status)
                if response.status == 401:
                    self._tokens.drop_if(thread_id, token)
                    raise TokenUnavailableError("token refused")
                return token
            try:
                envelope = Envelope[Refreshed].model_validate(jsonutil.loads(response.body))
                fresh = OboToken(envelope.data.token)
            except (ValidationError, jsonutil.StrictJsonError, TokenError):
                _LOG.warning("token refresh answer malformed for thread %s", thread_id)
                return token
            if self._keys is not None and not fresh.verify(self._keys):
                _LOG.warning("token refresh answer not signed by Core (thread %s)", thread_id)
                return token
            old, new = token.claims, fresh.claims
            if (
                new.thread_id != thread_id
                or new.tenant != old.tenant
                or new.graph != old.graph
                or new.assessment_version_id != old.assessment_version_id
                or new.segment != old.segment
                or not set(new.tools) <= set(old.tools)
            ):
                _LOG.warning("token refresh answer not for this run (thread %s)", thread_id)
                return token
            self._tokens.replace(thread_id, token, fresh)
            return self._tokens.get(thread_id) or fresh
