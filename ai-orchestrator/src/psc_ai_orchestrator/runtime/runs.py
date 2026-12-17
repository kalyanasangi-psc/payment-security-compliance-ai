"""Run manager: start, resume and cancel runs that Core asks for (ADR-0003 §2; LLD §5.1).

* A start or resume is accepted quickly and executes in a worker thread (Core's request times out
  after 5 s and is never retried, so a repeated thread id is a conflict).
* The OBO token goes into the in-memory :class:`TokenStore` and nowhere else. ``configurable`` holds
  the thread id, assessment version id and graph version only; the tool client and gateway travel as
  LangGraph's runtime context, which is not checkpointed.
* Cancel stops the run at the next node boundary. Limits end the segment as interrupted; a lost or
  refused token leaves the run waiting for Core to resume it.
* A cancel for a thread this service does not know leaves a tombstone for the token lifetime, so a
  start that arrives after its own cancel (separate connections: Core's compensating cancel can
  overtake a slow start) is refused with 409 and never runs (INTERNAL_TOOL_CONTRACTS.md §5).
"""

from __future__ import annotations

import logging
import threading
import time
from collections import OrderedDict
from collections.abc import Callable, Mapping
from concurrent.futures import Future, ThreadPoolExecutor
from dataclasses import dataclass, field
from typing import Any, Protocol

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import BaseCheckpointSaver
from langgraph.types import Command

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.checkpoint.saver import ThreadExistsError, ThreadInfo
from psc_ai_orchestrator.core.client import (
    CoreToolClient,
    CoreUnavailableError,
    TokenUnavailableError,
    ToolError,
    ToolRefusedError,
)
from psc_ai_orchestrator.core.models import CompleteRunInput, RunCompleted
from psc_ai_orchestrator.gateway.gateway import Gateway
from psc_ai_orchestrator.graphs import GRAPHS, GraphSpec, InputError
from psc_ai_orchestrator.graphs.common import Limits, RunContext, RunStoppedError
from psc_ai_orchestrator.tokens import OboToken, TokenError, TokenStore

_LOG = logging.getLogger(__name__)
MAX_DECISION_ENTRIES = 16
MAX_ENDED = 256
MAX_FUTURE_IAT = 60  # seconds of clock skew tolerated for a token's iat
# The OBO token lifetime plus the skew margin: no start for the thread can carry a valid token later.
TOMBSTONE_SECONDS = 15 * 60 + MAX_FUTURE_IAT  # review 1.5d L3: skew margin
MAX_TOMBSTONES = 10_000  # bounded memory; the oldest tombstone is dropped first


class Saver(Protocol):
    def register_thread(
        self, thread_id: str, tenant_id: str, graph: str, graph_version: str, assessment_version_id: str
    ) -> None: ...

    def thread(self, thread_id: str) -> ThreadInfo | None: ...

    def close_thread(self, thread_id: str) -> None: ...

    def purge(self, retention_days: int = 30) -> int: ...


def accept_token(
    value: object, thread_id: str, now: float, keys: list[Ed25519PublicKey] | None = None
) -> OboToken:
    """The checks a start or resume applies to Core's token before keeping it in memory. With
    Core's verification keys configured the signature is verified too (required outside local/test)."""
    ids.require_uuid(thread_id, "thread id")
    if not isinstance(value, str):
        raise RunRefusedError(400, "INVALID_TOKEN")
    try:
        token = OboToken(value)
    except TokenError:
        raise RunRefusedError(400, "INVALID_TOKEN") from None
    if keys is not None and not token.verify(keys):
        raise RunRefusedError(400, "INVALID_TOKEN")
    if token.claims.thread_id != thread_id:
        raise RunRefusedError(400, "TOKEN_NOT_FOR_RUN")
    if token.expires_within(0, now):
        raise RunRefusedError(400, "TOKEN_EXPIRED")
    if token.claims.issued_at > now + MAX_FUTURE_IAT:
        raise RunRefusedError(400, "TOKEN_NOT_YET_VALID")
    return token


class RunRefusedError(Exception):
    """A start, resume or cancel Core sent that cannot be accepted (status and a stable code)."""

    def __init__(self, status: int, code: str) -> None:
        super().__init__(code)
        self.status = status
        self.code = code


@dataclass
class RunHandle:
    thread_id: str
    tenant_id: str
    spec: GraphSpec
    assessment_version_id: str
    status: str = "accepted"
    cancel: threading.Event = field(default_factory=threading.Event)
    future: Future[None] | None = None
    last_code: str = ""
    segments: int = 0  # segments executed by this process (status only)
    # Core's segment number, from the signed token of the start or resume. End-of-segment reports
    # are keyed by it, never by ``segments``, which restarts with the process (gate 21 fix a).
    segment: int = 0
    context: RunContext | None = None
    model_requests: list[tuple[str, str]] = field(default_factory=list)  # (tool, outcome code), all segments


@dataclass(frozen=True)
class CancelledThread:
    """The answer to a cancel of a thread this service does not know: a no-op, remembered."""

    thread_id: str
    status: str = "cancelled"


def _decision(decision: object) -> dict[str, str]:
    if not isinstance(decision, Mapping) or len(decision) > MAX_DECISION_ENTRIES:
        raise RunRefusedError(400, "INVALID_DECISION")
    out: dict[str, str] = {}
    for key, value in decision.items():
        if not (ids.is_identifier(key) and ids.is_identifier(value)):
            # Review comments and other free text never enter the run (checkpointed resume value).
            raise RunRefusedError(400, "INVALID_DECISION")
        out[str(key)] = str(value)
    return out


class RunManager:
    def __init__(
        self,
        *,
        saver: Saver,
        checkpointer: BaseCheckpointSaver[Any],
        tools: CoreToolClient,
        gateway: Gateway,
        tokens: TokenStore,
        limits: Limits | None = None,
        workers: int = 8,
        max_active: int = 32,
        verification_keys: list[Ed25519PublicKey] | None = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self._keys = verification_keys
        self._max_active = max_active
        self._saver = saver
        self._tools = tools
        self._gateway = gateway
        self._tokens = tokens
        self._limits = limits or Limits()
        self._clock = clock
        self._lock = threading.Lock()
        self._runs: dict[str, RunHandle] = {}
        # Ended runs (completed, failed, cancelled) leave ``_runs``; a bounded, most-recent set is
        # kept for status queries. Resume and cancel reload ended runs from the saver.
        self._ended: OrderedDict[str, RunHandle] = OrderedDict()
        # Threads cancelled before any start arrived: thread id -> when the tombstone lapses (clock
        # seconds), oldest first. Checked by start under the lock.
        self._tombstones: OrderedDict[str, float] = OrderedDict()
        self._executor = ThreadPoolExecutor(max_workers=workers, thread_name_prefix="run")
        self._compiled = {
            key: spec.build().compile(checkpointer=checkpointer) for key, spec in GRAPHS.items()
        }

    # ---------- Core's operations ----------

    def start(
        self,
        thread_id: str,
        graph: str,
        graph_version: str,
        assessment_version_id: str,
        run_input: Mapping[str, str],
        token_value: str,
    ) -> RunHandle:
        spec = GRAPHS.get((graph, graph_version))
        if spec is None:
            raise RunRefusedError(400, "GRAPH_NOT_SUPPORTED")
        token = self._token(token_value, thread_id)
        claims = token.claims
        if claims.graph != graph or claims.assessment_version_id != assessment_version_id:
            raise RunRefusedError(400, "TOKEN_NOT_FOR_RUN")
        try:
            initial = spec.initial(run_input)
        except InputError:
            raise RunRefusedError(400, "INVALID_INPUT") from None
        with self._lock:
            if self._tombstoned(thread_id):
                # Core cancelled this thread before the start arrived: it must never run.
                _LOG.info("run start refused after cancel thread=%s", thread_id)
                raise RunRefusedError(409, "RUN_CANCELLED")
            if thread_id in self._runs:
                raise RunRefusedError(409, "THREAD_EXISTS")
            self._require_capacity()
            try:
                self._saver.register_thread(
                    thread_id, claims.tenant, graph, graph_version, assessment_version_id
                )
            except ThreadExistsError:
                raise RunRefusedError(409, "THREAD_EXISTS") from None
            handle = RunHandle(thread_id, claims.tenant, spec, assessment_version_id)
            handle.segment = claims.segment
            self._runs[thread_id] = handle
            self._tokens.put(thread_id, token)
            initial.update(
                threadId=thread_id, assessmentVersionId=assessment_version_id, graphVersion=graph_version
            )
            handle.future = self._executor.submit(self._execute, handle, initial)
        _LOG.info("run started thread=%s graph=%s", thread_id, graph)
        return handle

    def resume(self, thread_id: str, decision: object, token_value: str) -> RunHandle:
        decided = _decision(decision)
        token = self._token(token_value, thread_id)
        with self._lock:
            handle = self._runs.get(thread_id)
            if handle is None:
                info = self._saver.thread(thread_id)
                spec = GRAPHS.get((info.graph, info.graph_version)) if info is not None else None
                if info is None or spec is None:
                    raise RunRefusedError(404, "RUN_NOT_FOUND")
                # The token is checked against the run before anything about the run is revealed.
                claims = token.claims
                if (claims.tenant, claims.graph, claims.assessment_version_id) != (
                    info.tenant_id,
                    info.graph,
                    info.assessment_version_id,
                ):
                    raise RunRefusedError(400, "TOKEN_NOT_FOR_RUN")
                if info.closed:
                    raise RunRefusedError(409, "RUN_CLOSED")
                handle = RunHandle(
                    thread_id, info.tenant_id, spec, info.assessment_version_id, status="awaiting_resume"
                )
                self._runs[thread_id] = handle
            if token.claims.tenant != handle.tenant_id or token.claims.graph != handle.spec.name:
                raise RunRefusedError(400, "TOKEN_NOT_FOR_RUN")
            if token.claims.assessment_version_id != handle.assessment_version_id:
                raise RunRefusedError(400, "TOKEN_NOT_FOR_RUN")
            if handle.status in ("accepted", "running"):
                raise RunRefusedError(409, "RUN_ACTIVE")
            if handle.status in ("completed", "failed", "cancelled"):
                raise RunRefusedError(409, "RUN_CLOSED")
            self._require_capacity()
            self._tokens.put(thread_id, token)
            handle.segment = token.claims.segment
            handle.cancel = threading.Event()
            handle.status = "accepted"
            compiled = self._compiled[(handle.spec.name, handle.spec.version)]
            pending = compiled.get_state(self._config(handle)).interrupts
            # A list, never a dict: LangGraph reads a dict as interrupt-id -> value. Identifiers only
            # (it is checkpointed as the resume write).
            resume_value = ["resumed", *([k, v] for k, v in sorted(decided.items()))]
            payload: Any = Command(resume=resume_value) if pending else None
            handle.future = self._executor.submit(self._execute, handle, payload)
        _LOG.info("run resumed thread=%s", thread_id)
        return handle

    def cancel(self, thread_id: str) -> RunHandle | CancelledThread:
        ids.require_uuid(thread_id, "thread id")
        with self._lock:
            handle = self._runs.get(thread_id)
            if handle is None:
                ended = self._ended.get(thread_id)
                if ended is not None:
                    return ended
                info = self._saver.thread(thread_id)
                spec = GRAPHS.get((info.graph, info.graph_version)) if info is not None else None
                if info is None or spec is None:
                    # Unknown thread: a no-op success (§5) that a later start cannot get past.
                    self._tokens.drop(thread_id)
                    self._tombstone(thread_id)
                    _LOG.info("run cancel before start thread=%s", thread_id)
                    return CancelledThread(thread_id)
                handle = RunHandle(
                    thread_id, info.tenant_id, spec, info.assessment_version_id, status="cancelled"
                )
                if info.closed:
                    return handle  # nothing to stop; not kept in memory
                self._runs[thread_id] = handle
            handle.cancel.set()
            if handle.status not in ("accepted", "running"):
                handle.status = "cancelled" if handle.status not in ("completed", "failed") else handle.status
                self._tokens.drop(thread_id)
                self._saver.close_thread(thread_id)
                self._retire(handle)
        _LOG.info("run cancel requested thread=%s", thread_id)
        return handle

    def _tombstone(self, thread_id: str) -> None:
        """Caller holds the lock: remembers a cancelled thread; at most MAX_TOMBSTONES are kept."""
        now = self._clock()
        self._expire_tombstones(now)
        self._tombstones[thread_id] = now + TOMBSTONE_SECONDS
        self._tombstones.move_to_end(thread_id)
        while len(self._tombstones) > MAX_TOMBSTONES:
            evicted, _ = self._tombstones.popitem(last=False)
            # Not yet lapsed (expired ones were dropped above): a late start for it would now run.
            _LOG.warning("tombstone cap reached; evicted thread=%s", evicted)

    def _tombstoned(self, thread_id: str) -> bool:
        """Caller holds the lock: whether the thread was cancelled before it started."""
        now = self._clock()
        self._expire_tombstones(now)
        lapses = self._tombstones.get(thread_id)
        return lapses is not None and lapses > now

    def _expire_tombstones(self, now: float) -> None:
        while self._tombstones:
            oldest, lapses = next(iter(self._tombstones.items()))
            if lapses > now:
                break
            del self._tombstones[oldest]

    def tombstones(self) -> int:
        with self._lock:
            return len(self._tombstones)

    def get(self, thread_id: str) -> RunHandle | None:
        with self._lock:
            return self._runs.get(thread_id) or self._ended.get(thread_id)

    def _retire(self, handle: RunHandle) -> None:
        """Caller holds the lock: an ended run leaves the active map; at most MAX_ENDED are kept."""
        self._runs.pop(handle.thread_id, None)
        handle.context = None
        self._ended[handle.thread_id] = handle
        self._ended.move_to_end(handle.thread_id)
        while len(self._ended) > MAX_ENDED:
            self._ended.popitem(last=False)

    def active_runs(self) -> int:
        with self._lock:
            return len(self._runs)

    def wait(self, thread_id: str, timeout: float = 30.0) -> RunHandle:
        """Test helper: waits for the current segment of a run to end."""
        handle = self.get(thread_id)
        if handle is None or handle.future is None:
            raise KeyError(thread_id)
        handle.future.result(timeout=timeout)
        return handle

    def shutdown(self) -> None:
        with self._lock:
            for handle in self._runs.values():
                handle.cancel.set()
        self._executor.shutdown(wait=True, cancel_futures=True)

    def _require_capacity(self) -> None:
        """Bounded concurrency (caller holds the lock): Core sees 503 and fails the start or resume."""
        active = sum(1 for h in self._runs.values() if h.status in ("accepted", "running"))
        if active >= self._max_active:
            raise RunRefusedError(503, "CAPACITY")

    # ---------- Execution ----------

    def _token(self, value: str, thread_id: str) -> OboToken:
        return accept_token(value, thread_id, self._clock(), self._keys)

    @staticmethod
    def _config(handle: RunHandle) -> RunnableConfig:
        # Identifiers only (ADR-0018 rev 4): LangGraph copies these into checkpoint metadata.
        return {
            "configurable": {
                "thread_id": handle.thread_id,
                "assessment_version_id": handle.assessment_version_id,
                "graph_version": handle.spec.version,
            }
        }

    def _execute(self, handle: RunHandle, payload: Any) -> None:
        handle.status = "running"
        handle.segments += 1
        ctx = RunContext(
            thread_id=handle.thread_id,
            tenant_id=handle.tenant_id,
            assessment_version_id=handle.assessment_version_id,
            graph=handle.spec.name,
            graph_version=handle.spec.version,
            tools=self._tools,
            gateway=self._gateway,
            tokens=self._tokens,
            limits=self._limits,
            cancel=handle.cancel,
        )
        handle.context = ctx
        compiled = self._compiled[(handle.spec.name, handle.spec.version)]
        try:
            self._invoke(handle, ctx, compiled, payload)
        finally:
            handle.model_requests.extend(ctx.model_requests)

    def _invoke(self, handle: RunHandle, ctx: RunContext, compiled: Any, payload: Any) -> None:
        try:
            result = compiled.invoke(payload, self._config(handle), context=ctx, durability="sync")
            if isinstance(result, dict) and result.get("__interrupt__"):
                self._finish(handle, "interrupted", "", close=False)
            else:
                self._finish(handle, "completed", "", close=True)
        except RunStoppedError as e:
            if e.kind == "cancelled":
                self._finish(handle, "cancelled", e.code, close=True)
            elif e.kind == "token":
                self._finish(handle, "awaiting_resume", e.code, close=False)
            elif e.kind == "limit":
                self._report(handle, "interrupted", f"complete|limit|{handle.segment}")
                self._finish(handle, "interrupted", e.code, close=False)
            elif e.kind == "failed_reported":
                self._finish(handle, "failed", e.code, close=True)
            else:
                self._report(handle, "failed", f"complete|failed|{handle.segment}")
                self._finish(handle, "failed", e.code, close=True)
        except TokenUnavailableError:
            self._finish(handle, "awaiting_resume", "TOKEN_UNAVAILABLE", close=False)
        except ToolRefusedError as e:
            if e.status == 401:
                self._finish(handle, "awaiting_resume", "TOKEN_REFUSED", close=False)
            else:
                self._report(handle, "failed", f"complete|failed|{handle.segment}")
                self._finish(handle, "failed", e.code, close=True)
        except CoreUnavailableError:
            self._finish(handle, "awaiting_resume", "CORE_UNAVAILABLE", close=False)
        except Exception as e:  # noqa: BLE001 - a run never takes the service down; type only, no content
            _LOG.error("run failed thread=%s error=%s", handle.thread_id, type(e).__name__)
            self._report(handle, "failed", f"complete|failed|{handle.segment}")
            self._finish(handle, "failed", "INTERNAL_ERROR", close=True)

    def _report(self, handle: RunHandle, outcome: str, step: str) -> None:
        """Best effort ``complete_run`` when the graph could not end the segment itself. The
        unescalated requirements come from the last checkpoint, so none is lost at a limit."""
        unreviewed: list[str] = []
        try:
            compiled = self._compiled[(handle.spec.name, handle.spec.version)]
            values = compiled.get_state(self._config(handle)).values
            unreviewed = list(dict.fromkeys(values.get("unescalated") or []))
        except Exception:  # noqa: BLE001 - reporting must not fail the failure path
            _LOG.warning("no checkpoint state for thread=%s", handle.thread_id)
        try:
            self._tools.call(
                handle.thread_id,
                "complete_run",
                CompleteRunInput(outcome=outcome, unreviewedRequirements=unreviewed or None),  # type: ignore[arg-type]
                RunCompleted,
                step=step,
            )
        except ToolError:
            _LOG.warning("complete_run(%s) not accepted for thread=%s", outcome, handle.thread_id)

    def _finish(self, handle: RunHandle, status: str, code: str, *, close: bool) -> None:
        with self._lock:
            handle.status = status
            handle.last_code = code
            if close or status in ("awaiting_resume", "interrupted"):
                self._tokens.drop(handle.thread_id)
            if close:
                self._retire(handle)
        if close:
            try:
                self._saver.close_thread(handle.thread_id)
            except Exception:  # noqa: BLE001
                _LOG.warning("could not close thread=%s", handle.thread_id)
        _LOG.info("run segment ended thread=%s status=%s code=%s", handle.thread_id, status, code or "-")
