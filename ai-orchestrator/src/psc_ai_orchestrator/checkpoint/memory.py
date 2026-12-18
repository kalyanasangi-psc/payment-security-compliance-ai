"""In-process checkpoint saver for the local and test profiles only (refused elsewhere).

Same thread registry, identifiers-only metadata check and plaintext guard as the PostgreSQL saver;
no encryption because nothing leaves the process. Used by the Java end-to-end test, which starts
the AI service as a subprocess without a checkpoint database.
"""

from __future__ import annotations

import dataclasses
import threading
from collections.abc import Callable, Sequence
from typing import Any

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import ChannelVersions, Checkpoint, CheckpointMetadata, get_checkpoint_metadata
from langgraph.checkpoint.memory import InMemorySaver

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.checkpoint import metadata as metadata_check
from psc_ai_orchestrator.checkpoint.saver import (
    CheckpointFencedError,
    PlaintextRefusedError,
    ThreadExistsError,
    ThreadInfo,
    segment_of,
)


class MemoryCheckpointSaver(InMemorySaver):
    def __init__(self, *, plaintext_guard: Callable[[str, bytes], bool] | None = None) -> None:
        super().__init__()
        self._guard = plaintext_guard
        self._threads: dict[str, ThreadInfo] = {}
        self._lock = threading.Lock()

    def register_thread(
        self,
        thread_id: str,
        tenant_id: str,
        graph: str,
        graph_version: str,
        assessment_version_id: str,
        segment: int = 1,
    ) -> None:
        ids.require_uuid(thread_id, "thread id")
        with self._lock:
            if thread_id in self._threads:
                raise ThreadExistsError("thread already started")
            self._threads[thread_id] = ThreadInfo(
                thread_id, tenant_id, graph, graph_version, assessment_version_id, False, int(segment)
            )

    def thread(self, thread_id: str) -> ThreadInfo | None:
        with self._lock:
            return self._threads.get(thread_id)

    def close_thread(self, thread_id: str, segment: int | None = None) -> bool:
        with self._lock:
            info = self._threads.get(thread_id)
            if info is None:
                return False
            if segment is not None and not self._current(info, segment):
                return False
            self._threads[thread_id] = dataclasses.replace(info, closed=True)
            return True

    def stop_thread(self, thread_id: str, segment: int) -> bool:
        with self._lock:
            info = self._threads.get(thread_id)
            if info is None or info.segment > segment:
                return False
            self._threads[thread_id] = dataclasses.replace(info, stopped=True)
            return True

    def advance_thread(self, thread_id: str, segment: int) -> bool:
        with self._lock:
            info = self._threads.get(thread_id)
            if info is None or info.closed or info.segment >= segment:
                return False
            self._threads[thread_id] = dataclasses.replace(info, segment=segment, stopped=False)
            return True

    @staticmethod
    def _current(info: ThreadInfo, segment: int | None) -> bool:
        return not info.closed and not info.stopped and (segment is None or info.segment == segment)

    def _fence(self, config: RunnableConfig) -> None:
        """Caller holds the lock. Like the PostgreSQL saver: an unknown thread or a write that is not
        the current segment's is refused (R2 review L2)."""
        thread_id = str(config["configurable"]["thread_id"])
        segment = segment_of(config)
        info = self._threads.get(thread_id)
        if info is None or not self._current(info, segment):
            raise CheckpointFencedError("checkpoint write refused by the segment fence")

    def purge(self, retention_days: int = 30) -> int:
        return 0  # process memory only; gone on restart

    def _check(self, thread_id: str, value: Any) -> None:
        if self._guard is not None and not self._guard(thread_id, self.serde.dumps_typed(value)[1]):
            raise PlaintextRefusedError("checkpoint content refused by the guard")

    def put(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        metadata_check.check(get_checkpoint_metadata(config, metadata))
        self._check(str(config["configurable"]["thread_id"]), checkpoint)
        with self._lock:  # the fence and the write together, as one transaction would
            self._fence(config)
            return super().put(config, checkpoint, metadata, new_versions)

    def put_writes(
        self, config: RunnableConfig, writes: Sequence[tuple[str, Any]], task_id: str, task_path: str = ""
    ) -> None:
        for _, value in writes:
            self._check(str(config["configurable"]["thread_id"]), value)
        with self._lock:
            self._fence(config)
            super().put_writes(config, writes, task_id, task_path)
