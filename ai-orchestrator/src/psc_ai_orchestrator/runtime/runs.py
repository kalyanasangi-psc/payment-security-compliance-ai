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
from typing import Any, Literal, Protocol

from cryptography.hazmat.primitives.asymmetric.ec import EllipticCurvePublicKey
from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import BaseCheckpointSaver
from langgraph.types import Command

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.checkpoint.saver import CheckpointFencedError, ThreadExistsError, ThreadInfo
from psc_ai_orchestrator.core.client import (
    CoreToolClient,
    CoreUnavailableError,
    RunNotActiveError,
    TokenUnavailableError,
    ToolError,
    ToolRefusedError,
)
from psc_ai_orchestrator.core.models import CompleteRunInput, RunCompleted
from psc_ai_orchestrator.gateway.gateway import Gateway
from psc_ai_orchestrator.gateway.types import GatewayStoppedError
from psc_ai_orchestrator.graphs import GRAPHS, GraphSpec, InputError
from psc_ai_orchestrator.graphs.common import Limits, RunContext, RunStoppedError
from psc_ai_orchestrator.tokens import OboToken, TokenError, TokenStore

_LOG = logging.getLogger(__name__)
MAX_DECISION_ENTRIES = 16
# What ends a run without a word about its requirements.
_STOPPED_BY: dict[str, Literal["spending_limit", "model_unavailable"]] = {
    "SPENDING_LIMIT": "spending_limit",
    "MODEL_UNAVAILABLE": "model_unavailable",
}
MAX_ENDED = 256
MAX_FUTURE_IAT = 60  # seconds of clock skew tolerated for a token's iat
# The OBO token lifetime plus the skew margin: no start for the thread can carry a valid token later.
TOMBSTONE_SECONDS = 15 * 60 + MAX_FUTURE_IAT  # review 1.5d L3: skew margin
MAX_TOMBSTONES = 10_000  # bounded memory; the oldest tombstone is dropped first
MAX_SEGMENT = 1_000_000  # Core's segment numbers, as the stop endpoint and checkpoint metadata bound them


class Saver(Protocol):
    def register_thread(
        self,
        thread_id: str,
        tenant_id: str,
        graph: str,
        graph_version: str,
        assessment_version_id: str,
        segment: int = 1,
    ) -> None: ...

    def thread(self, thread_id: str) -> ThreadInfo | None: ...

    def close_thread(self, thread_id: str, segment: int | None = None) -> bool: ...

    def stop_thread(self, thread_id: str, segment: int) -> bool: ...

    def advance_thread(self, thread_id: str, segment: int) -> bool: ...

    def purge(self, retention_days: int = 30) -> int: ...


def accept_token(
    value: object, thread_id: str, now: float, keys: list[EllipticCurvePublicKey] | None = None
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
    if not 1 <= token.claims.segment <= MAX_SEGMENT:
        raise RunRefusedError(400, "INVALID_TOKEN")  # R2 review L4: bounded like the stop endpoint
    return token


class RunRefusedError(Exception):
    """A start, resume or cancel Core sent that cannot be accepted (status and a stable code)."""

    def __init__(self, status: int, code: str) -> None:
        super().__init__(code)
        self.status = status
        self.code = code


@dataclass
class Execution:
    """One start or resume of a thread (ADR-0003 amendment 2): its own segment, stop and cancel
    flags and completion, never shared with a later execution of the same thread."""

    segment: int
    stop: threading.Event = field(default_factory=threading.Event)
    cancel: threading.Event = field(default_factory=threading.Event)
    done: threading.Event = field(default_factory=threading.Event)
    future: Future[None] | None = None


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
    execution: Execution | None = None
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
        verification_keys: list[EllipticCurvePublicKey] | None = None,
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
                    thread_id, claims.tenant, graph, graph_version, assessment_version_id, claims.segment
                )
            except ThreadExistsError:
                raise RunRefusedError(409, "THREAD_EXISTS") from None
            handle = RunHandle(thread_id, claims.tenant, spec, assessment_version_id)
            handle.segment = claims.segment
            execution = Execution(claims.segment, cancel=handle.cancel)
            handle.execution = execution
            self._runs[thread_id] = handle
            self._tokens.put(thread_id, token)
            initial.update(
                threadId=thread_id, assessmentVersionId=assessment_version_id, graphVersion=graph_version
            )
            try:
                execution.future = self._executor.submit(self._execute, handle, execution, initial)
            except RuntimeError:
                # The service is shutting down: nothing runs; Core fails the start (review M3).
                self._runs.pop(thread_id, None)
                self._tokens.drop_segment(thread_id, execution.segment)
                raise RunRefusedError(503, "CAPACITY") from None
            handle.future = execution.future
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
            previous = handle.execution
            if previous is not None and token.claims.segment <= previous.segment:
                # Not a later segment (a duplicate or an older token): never disturbs the current
                # execution (R2 review L5).
                raise RunRefusedError(409, "RUN_ACTIVE" if not previous.done.is_set() else "RUN_STOPPED")
            if previous is not None and not previous.done.is_set():
                # The previous segment's execution still runs here (a lost segment whose worker is
                # slow, not dead): stop it, and let Core keep the run resumable (ADR-0003 am. 2).
                previous.stop.set()
                raise RunRefusedError(409, "PREVIOUS_SEGMENT_ACTIVE")
            if handle.status in ("accepted", "running"):
                raise RunRefusedError(409, "RUN_ACTIVE")
            if handle.status in ("completed", "failed", "cancelled"):
                raise RunRefusedError(409, "RUN_CLOSED")
            self._require_capacity()
            segment = token.claims.segment
            compiled = self._compiled[(handle.spec.name, handle.spec.version)]
            # Read before the fence moves, so a failure here leaves nothing changed (review M3).
            pending = compiled.get_state(self._config(handle, segment)).interrupts
            # The checkpoint fence moves to the new segment (never backwards): no older execution,
            # here or in another process, can write to the thread from now on.
            if not self._saver.advance_thread(thread_id, segment):
                raise RunRefusedError(409, "RUN_STOPPED")
            # A list, never a dict: LangGraph reads a dict as interrupt-id -> value. Identifiers only
            # (it is checkpointed as the resume write).
            resume_value = ["resumed", *([k, v] for k, v in sorted(decided.items()))]
            payload: Any = Command(resume=resume_value) if pending else None
            execution = Execution(segment)
            try:
                execution.future = self._executor.submit(self._execute, handle, execution, payload)
            except RuntimeError:
                # The service is shutting down: the run stays resumable (review M3).
                raise RunRefusedError(503, "CAPACITY") from None
            self._tokens.put(thread_id, token)
            handle.segment = segment
            handle.cancel = execution.cancel
            handle.execution = execution
            handle.status = "accepted"
            handle.future = execution.future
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
                if info is not None and spec is None:
                    # Begun with a graph version this program no longer has (ADR-0033 amendment 6):
                    # nothing of it runs here, and closing the thread fences out any older process.
                    self._tokens.drop(thread_id)
                    self._saver.close_thread(thread_id)
                    _LOG.info("run cancel of an earlier graph version thread=%s", thread_id)
                    return CancelledThread(thread_id)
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
            if handle.execution is not None:
                handle.execution.cancel.set()
            if handle.status not in ("accepted", "running"):
                handle.status = "cancelled" if handle.status not in ("completed", "failed") else handle.status
                self._tokens.drop(thread_id)
                self._retire(handle)
        # Core's cancel closes the thread whatever its segment or stopped flag (ADR-0003 am. 2 point
        # 6; R2 review M2): a running or stopped execution is fenced out at once, and is retired when
        # it returns.
        self._saver.close_thread(thread_id)
        _LOG.info("run cancel requested thread=%s", thread_id)
        return handle

    def stop(self, thread_id: str, segment: int) -> bool:
        """Core's stop of a lost segment (ADR-0003 amendment 2). Stops this process's execution of
        ``segment`` or an earlier one, keeping the thread open and resumable, and sets the checkpoint
        fence so no execution of those segments, in any process, can write again. A later segment's
        execution is left alone. True when nothing of those segments runs here any more (202);
        False while one still does (409 STOPPING: Core asks again)."""
        ids.require_uuid(thread_id, "thread id")
        pending = False
        with self._lock:
            handle = self._runs.get(thread_id)
            execution = handle.execution if handle is not None else None
            if handle is not None and execution is not None and execution.segment <= segment:
                if not execution.done.is_set():
                    execution.stop.set()
                    if execution.future is not None and execution.future.cancel():
                        # Queued, never started: nothing to wait for.
                        execution.done.set()
                        handle.status = "awaiting_resume"
                        handle.last_code = "STOPPED"
                        self._tokens.drop_segment(thread_id, execution.segment)
                    else:
                        pending = True
        self._saver.stop_thread(thread_id, segment)
        _LOG.info("run stop thread=%s segment=%s pending=%s", thread_id, segment, pending)
        return not pending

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
        """Service shutdown (SIGTERM: a deploy, a drain, an eviction): every execution stops at its
        next check without closing its thread, so Core can resume it (ADR-0003 amendment 2, round
        2 H1); never the cancel event, which would close the threads."""
        with self._lock:
            for handle in self._runs.values():
                if handle.execution is not None:
                    handle.execution.stop.set()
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
    def _config(handle: RunHandle, segment: int) -> RunnableConfig:
        # Identifiers only (ADR-0018 rev 4): LangGraph copies these into checkpoint metadata. The
        # segment is the execution's own (a snapshot), for the checkpoint fence (ADR-0003 am. 2).
        return {
            "configurable": {
                "thread_id": handle.thread_id,
                "assessment_version_id": handle.assessment_version_id,
                "graph_version": handle.spec.version,
                "segment": segment,
            }
        }

    def _execute(self, handle: RunHandle, execution: Execution, payload: Any) -> None:
        try:
            with self._lock:
                if handle.execution is execution:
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
                cancel=execution.cancel,
                segment=execution.segment,
                stop=execution.stop,
            )
            handle.context = ctx
            compiled = self._compiled[(handle.spec.name, handle.spec.version)]
            try:
                self._invoke(handle, execution, ctx, compiled, payload)
            finally:
                handle.model_requests.extend(ctx.model_requests)
        finally:
            execution.done.set()

    def _invoke(
        self, handle: RunHandle, execution: Execution, ctx: RunContext, compiled: Any, payload: Any
    ) -> None:
        segment = execution.segment
        try:
            result = compiled.invoke(payload, self._config(handle, segment), context=ctx, durability="sync")
            if isinstance(result, dict) and result.get("__interrupt__"):
                self._finish(handle, execution, "interrupted", "", close=False)
            else:
                self._finish(handle, execution, "completed", "", close=True)
        except RunStoppedError as e:
            if e.kind == "stopped":
                # Stopped by Core or by shutdown: the thread stays open, nothing is reported.
                self._finish(handle, execution, "awaiting_resume", e.code, close=False)
            elif e.kind == "cancelled":
                self._finish(handle, execution, "cancelled", e.code, close=True)
            elif e.kind == "token":
                self._finish(handle, execution, "awaiting_resume", e.code, close=False)
            elif e.kind == "limit":
                self._report(handle, execution, "interrupted", f"complete|limit|{segment}")
                self._finish(handle, execution, "interrupted", e.code, close=False)
            elif e.kind == "failed_reported":
                self._finish(handle, execution, "failed", e.code, close=True)
            else:
                self._report(handle, execution, "failed", f"complete|failed|{segment}", e.code)
                self._finish(handle, execution, "failed", e.code, close=True)
        except RunNotActiveError as e:
            # Core says the run is not active for this segment (or this execution was stopped or
            # superseded): end without writing state or reporting (ADR-0003 amendment 2).
            self._finish(handle, execution, "awaiting_resume", e.code, close=False)
        except CheckpointFencedError:
            self._finish(handle, execution, "awaiting_resume", "CHECKPOINT_FENCED", close=False)
        except GatewayStoppedError:
            self._finish(handle, execution, "awaiting_resume", "STOPPED", close=False)
        except TokenUnavailableError:
            self._finish(handle, execution, "awaiting_resume", "TOKEN_UNAVAILABLE", close=False)
        except ToolRefusedError as e:
            if e.status == 401:
                self._finish(handle, execution, "awaiting_resume", "TOKEN_REFUSED", close=False)
            else:
                self._report(handle, execution, "failed", f"complete|failed|{segment}", e.code)
                self._finish(handle, execution, "failed", e.code, close=True)
        except CoreUnavailableError:
            self._finish(handle, execution, "awaiting_resume", "CORE_UNAVAILABLE", close=False)
        except Exception as e:  # noqa: BLE001 - a run never takes the service down; type only, no content
            _LOG.error("run failed thread=%s error=%s", handle.thread_id, type(e).__name__)
            self._report(handle, execution, "failed", f"complete|failed|{segment}")
            self._finish(handle, execution, "failed", "INTERNAL_ERROR", close=True)

    def _report(
        self, handle: RunHandle, execution: Execution, outcome: str, step: str, code: str = ""
    ) -> None:
        """Best effort ``complete_run`` when the graph could not end the segment itself. The
        unescalated requirements come from the last checkpoint, so none is lost at a limit."""
        unreviewed: list[str] = []
        try:
            compiled = self._compiled[(handle.spec.name, handle.spec.version)]
            values = compiled.get_state(self._config(handle, execution.segment)).values
            unreviewed = list(dict.fromkeys(values.get("unescalated") or []))
        except Exception:  # noqa: BLE001 - reporting must not fail the failure path
            _LOG.warning("no checkpoint state for thread=%s", handle.thread_id)
        try:
            self._tools.call(
                handle.thread_id,
                "complete_run",
                CompleteRunInput(
                    outcome=outcome,  # type: ignore[arg-type]
                    unreviewedRequirements=unreviewed or None,
                    stoppedBy=_STOPPED_BY.get(code) if outcome == "failed" else None,
                ),
                RunCompleted,
                step=step,
                segment=execution.segment,
                stop=execution.stop,
            )
        except ToolError:
            _LOG.warning("complete_run(%s) not accepted for thread=%s", outcome, handle.thread_id)

    def _finish(
        self, handle: RunHandle, execution: Execution, status: str, code: str, *, close: bool
    ) -> None:
        with self._lock:
            # An execution that a later one has replaced never changes the run's state or token.
            current = handle.execution is execution
            cancelled = execution.cancel.is_set()
            if current:
                handle.status = "cancelled" if cancelled else status
                handle.last_code = code
            if close or cancelled or status in ("awaiting_resume", "interrupted"):
                self._tokens.drop_segment(handle.thread_id, execution.segment)
            if (close or cancelled) and current:
                self._retire(handle)
        if close:
            try:
                # Fenced: refused when the segment is no longer current, stopped or closed.
                if not self._saver.close_thread(handle.thread_id, execution.segment):
                    _LOG.warning("close refused by the fence thread=%s", handle.thread_id)
            except Exception:  # noqa: BLE001
                _LOG.warning("could not close thread=%s", handle.thread_id)
        _LOG.info("run segment ended thread=%s status=%s code=%s", handle.thread_id, status, code or "-")
