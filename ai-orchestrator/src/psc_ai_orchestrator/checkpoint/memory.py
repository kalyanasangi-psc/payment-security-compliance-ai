"""In-process checkpoint saver for the local and test profiles only (refused elsewhere).

Same thread registry, identifiers-only metadata check and plaintext guard as the PostgreSQL saver;
no encryption because nothing leaves the process. Used by the Java end-to-end test, which starts
the AI service as a subprocess without a checkpoint database.
"""

from __future__ import annotations

import threading
from collections.abc import Callable, Sequence
from typing import Any

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import ChannelVersions, Checkpoint, CheckpointMetadata, get_checkpoint_metadata
from langgraph.checkpoint.memory import InMemorySaver

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.checkpoint import metadata as metadata_check
from psc_ai_orchestrator.checkpoint.saver import PlaintextRefusedError, ThreadExistsError, ThreadInfo


class MemoryCheckpointSaver(InMemorySaver):
    def __init__(self, *, plaintext_guard: Callable[[str, bytes], bool] | None = None) -> None:
        super().__init__()
        self._guard = plaintext_guard
        self._threads: dict[str, ThreadInfo] = {}
        self._lock = threading.Lock()

    def register_thread(
        self, thread_id: str, tenant_id: str, graph: str, graph_version: str, assessment_version_id: str
    ) -> None:
        ids.require_uuid(thread_id, "thread id")
        with self._lock:
            if thread_id in self._threads:
                raise ThreadExistsError("thread already started")
            self._threads[thread_id] = ThreadInfo(
                thread_id, tenant_id, graph, graph_version, assessment_version_id, False
            )

    def thread(self, thread_id: str) -> ThreadInfo | None:
        with self._lock:
            return self._threads.get(thread_id)

    def close_thread(self, thread_id: str) -> None:
        with self._lock:
            info = self._threads.get(thread_id)
            if info is not None:
                self._threads[thread_id] = ThreadInfo(
                    info.thread_id,
                    info.tenant_id,
                    info.graph,
                    info.graph_version,
                    info.assessment_version_id,
                    True,
                )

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
        return super().put(config, checkpoint, metadata, new_versions)

    def put_writes(
        self, config: RunnableConfig, writes: Sequence[tuple[str, Any]], task_id: str, task_path: str = ""
    ) -> None:
        for _, value in writes:
            self._check(str(config["configurable"]["thread_id"]), value)
        super().put_writes(config, writes, task_id, task_path)
