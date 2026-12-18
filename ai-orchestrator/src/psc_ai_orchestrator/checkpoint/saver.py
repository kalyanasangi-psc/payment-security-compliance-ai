"""PostgreSQL checkpoint saver over pg8000 (ADR-0003 §4-6; LLD §5.2).

* Separate database and role (``psc_checkpoints``): the role has DML on these tables only; the
  schema is applied by an administrator (:func:`apply_schema`). The AI service has no tenant-data
  database credentials (ADR-0021).
* Every checkpoint and every pending write is serialised by LangGraph's serializer, then encrypted
  with the tenant's data key (AES-256-GCM, associated data tenant + thread).
* Metadata is stored as plain JSON only after :func:`metadata.check` has confirmed it holds
  identifiers only; anything else is refused and nothing is written.
* An optional plaintext guard (the run manager passes one that looks for the thread's OBO token)
  refuses a blob before encryption.
* Retention: threads are purged 30 days after closure or last activity.
"""

from __future__ import annotations

import asyncio
import json
import queue
import random
from collections.abc import AsyncIterator, Callable, Iterator, Sequence
from contextlib import contextmanager
from dataclasses import dataclass
from importlib import resources
from typing import Any

import pg8000.native
from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import (
    WRITES_IDX_MAP,
    BaseCheckpointSaver,
    ChannelVersions,
    Checkpoint,
    CheckpointMetadata,
    CheckpointTuple,
    get_checkpoint_id,
    get_checkpoint_metadata,
)

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.checkpoint import metadata as metadata_check
from psc_ai_orchestrator.checkpoint.crypto import KeyRing, LocalKek

RETENTION_DAYS = 30
_WRITE_COLUMNS = (
    "INSERT INTO ckpt_write (thread_id, checkpoint_ns, checkpoint_id, task_id, idx, channel, type, payload, "
    "task_path) VALUES (CAST(:t AS uuid), :ns, :c, :task, :idx, :ch, :k, :p, :path) "
    "ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id, task_id, idx) "
)
_WRITE = _WRITE_COLUMNS + "DO NOTHING"
# Special writes (errors, interrupts, resume values) replace an earlier one for the same task.
_WRITE_SPECIAL = (
    _WRITE_COLUMNS
    + "DO UPDATE SET channel = EXCLUDED.channel, type = EXCLUDED.type, payload = EXCLUDED.payload"
)
TABLES = ("ckpt_thread", "ckpt_checkpoint", "ckpt_write", "ckpt_tenant_key")


class ThreadExistsError(Exception):
    """A run with this thread id was already started (Core treats it as a conflict)."""


class PlaintextRefusedError(Exception):
    """The plaintext guard found something that must never be checkpointed."""


class CheckpointFencedError(Exception):
    """A write, close or delete by an execution whose segment is no longer the thread's current
    one, or after the thread was stopped or closed (ADR-0003 amendment 2): refused, rolled back."""


def segment_of(config: RunnableConfig) -> int:
    """The writing execution's segment from ``configurable``. Required: a write without one is
    refused rather than fenced on less (R2 review L1)."""
    value = config.get("configurable", {}).get("segment")
    if not isinstance(value, int) or isinstance(value, bool) or value < 1:
        raise CheckpointFencedError("a checkpoint write must carry its segment")
    return value


# The fence, run in the write's own transaction: the thread is current for the segment (when one is
# given), not stopped and not closed; no row means refused.
_FENCE = (
    "UPDATE ckpt_thread SET last_activity_at = now() WHERE thread_id = CAST(:t AS uuid) "
    "AND NOT stopped AND closed_at IS NULL AND segment = :s RETURNING thread_id"
)


@dataclass(frozen=True, slots=True)
class ThreadInfo:
    thread_id: str
    tenant_id: str
    graph: str
    graph_version: str
    assessment_version_id: str
    closed: bool
    segment: int = 1
    stopped: bool = False


def schema_sql() -> str:
    return resources.files("psc_ai_orchestrator.checkpoint").joinpath("schema.sql").read_text("utf-8")


def apply_schema(admin: pg8000.native.Connection, role: str) -> None:
    """Creates the tables as the administrator and grants the service role DML on them only."""
    if ids.GRAPH.fullmatch(role) is None:
        raise ValueError("role must be a simple identifier")
    sql = "\n".join(line for line in schema_sql().splitlines() if not line.lstrip().startswith("--"))
    for statement in sql.split(";"):
        if statement.strip():
            admin.run(statement)
    for table in TABLES:
        admin.run(f"GRANT SELECT, INSERT, UPDATE, DELETE ON {table} TO {role}")


class Pool:
    """A small blocking pool of pg8000 connections (they are not thread-safe)."""

    def __init__(self, connect: Callable[[], pg8000.native.Connection], size: int = 4) -> None:
        self._connect = connect
        self._idle: queue.LifoQueue[pg8000.native.Connection] = queue.LifoQueue()
        self._slots = queue.Queue[None]()
        for _ in range(size):
            self._slots.put(None)

    @contextmanager
    def connection(self) -> Iterator[pg8000.native.Connection]:
        self._slots.get()
        try:
            try:
                conn = self._idle.get_nowait()
            except queue.Empty:
                conn = self._connect()
            try:
                yield conn
            except (pg8000.native.InterfaceError, OSError):
                conn.close()
                raise
            self._idle.put(conn)
        finally:
            self._slots.put(None)

    def close(self) -> None:
        while True:
            try:
                self._idle.get_nowait().close()
            except queue.Empty:
                return


class PostgresCheckpointSaver(BaseCheckpointSaver[str]):
    def __init__(
        self,
        pool: Pool,
        kek: LocalKek,
        *,
        plaintext_guard: Callable[[str, bytes], bool] | None = None,
    ) -> None:
        super().__init__()
        self._pool = pool
        self._keys = KeyRing(kek, self._load_key, self._store_key)
        self._guard = plaintext_guard
        self._tenants: dict[str, str] = {}

    # ---------- Threads ----------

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
        ids.require_uuid(tenant_id, "tenant id")
        ids.require_uuid(assessment_version_id, "assessment version id")
        with self._pool.connection() as conn:
            rows = conn.run(
                "INSERT INTO ckpt_thread (thread_id, tenant_id, graph, graph_version, assessment_version_id, "
                "segment) VALUES (CAST(:t AS uuid), CAST(:n AS uuid), :g, :v, CAST(:a AS uuid), :s) "
                "ON CONFLICT (thread_id) DO NOTHING RETURNING thread_id",
                t=thread_id,
                n=tenant_id,
                g=graph,
                v=graph_version,
                a=assessment_version_id,
                s=int(segment),
            )
        if not rows:
            raise ThreadExistsError("thread already started")
        self._tenants[thread_id] = tenant_id

    def thread(self, thread_id: str) -> ThreadInfo | None:
        with self._pool.connection() as conn:
            rows = conn.run(
                "SELECT thread_id::text, tenant_id::text, graph, graph_version, assessment_version_id::text, "
                "closed_at IS NOT NULL, segment, stopped FROM ckpt_thread WHERE thread_id = CAST(:t AS uuid)",
                t=thread_id,
            )
        if not rows:
            return None
        r = rows[0]
        return ThreadInfo(r[0], r[1], r[2], r[3], r[4], bool(r[5]), int(r[6]), bool(r[7]))

    def close_thread(self, thread_id: str, segment: int | None = None) -> bool:
        """Closes the thread. Core's cancel closes it whatever its segment (``segment`` None); an
        execution's close carries its segment and is fenced like a write. False when refused."""
        with self._pool.connection() as conn:
            if segment is None:
                rows = conn.run(
                    "UPDATE ckpt_thread SET closed_at = coalesce(closed_at, now()), last_activity_at = now() "
                    "WHERE thread_id = CAST(:t AS uuid) RETURNING thread_id",
                    t=thread_id,
                )
            else:
                rows = conn.run(
                    "UPDATE ckpt_thread SET closed_at = now(), last_activity_at = now() "
                    "WHERE thread_id = CAST(:t AS uuid) AND segment = :s AND NOT stopped "
                    "AND closed_at IS NULL RETURNING thread_id",
                    t=thread_id,
                    s=int(segment),
                )
        return bool(rows)

    def stop_thread(self, thread_id: str, segment: int) -> bool:
        """Core's stop of segment ``segment`` (ADR-0003 amendment 2): no execution of that segment or
        an earlier one may write, close or delete from now on. A later segment is left alone."""
        with self._pool.connection() as conn:
            rows = conn.run(
                "UPDATE ckpt_thread SET stopped = true, last_activity_at = now() "
                "WHERE thread_id = CAST(:t AS uuid) AND segment <= :s RETURNING thread_id",
                t=thread_id,
                s=int(segment),
            )
        return bool(rows)

    def advance_thread(self, thread_id: str, segment: int) -> bool:
        """A resume moves the fence to the new segment, never backwards; False when refused."""
        with self._pool.connection() as conn:
            rows = conn.run(
                "UPDATE ckpt_thread SET segment = :s, stopped = false, last_activity_at = now() "
                "WHERE thread_id = CAST(:t AS uuid) AND segment < :s AND closed_at IS NULL "
                "RETURNING thread_id",
                t=thread_id,
                s=int(segment),
            )
        return bool(rows)

    def purge(self, retention_days: int = RETENTION_DAYS) -> int:
        """Deletes threads (and, by cascade, their checkpoints and writes) past retention."""
        with self._pool.connection() as conn:
            rows = conn.run(
                "DELETE FROM ckpt_thread WHERE COALESCE(closed_at, last_activity_at) "
                "< now() - make_interval(days => :d) RETURNING thread_id",
                d=int(retention_days),
            )
        for (thread_id,) in rows:
            self._tenants.pop(str(thread_id), None)
        return len(rows)

    def _tenant(self, thread_id: str) -> str:
        tenant = self._tenants.get(thread_id)
        if tenant is None:
            info = self.thread(thread_id)
            if info is None:
                raise KeyError("thread not registered")
            tenant = info.tenant_id
            self._tenants[thread_id] = tenant
        return tenant

    # ---------- Keys ----------

    def _load_key(self, tenant_id: str) -> bytes | None:
        with self._pool.connection() as conn:
            rows = conn.run(
                "SELECT wrapped FROM ckpt_tenant_key WHERE tenant_id = CAST(:t AS uuid)", t=tenant_id
            )
        return bytes(rows[0][0]) if rows else None

    def _store_key(self, tenant_id: str, wrapped: bytes) -> bytes:
        with self._pool.connection() as conn:
            conn.run(
                "INSERT INTO ckpt_tenant_key (tenant_id, key_version, wrapped) VALUES (CAST(:t AS uuid), "
                "1, :w) "
                "ON CONFLICT (tenant_id) DO NOTHING",
                t=tenant_id,
                w=wrapped,
            )
            rows = conn.run(
                "SELECT wrapped FROM ckpt_tenant_key WHERE tenant_id = CAST(:t AS uuid)", t=tenant_id
            )
        return bytes(rows[0][0])

    def shred_tenant(self, tenant_id: str) -> None:
        """Crypto-shred: the tenant's wrapped data key is deleted; its blobs become unreadable."""
        with self._pool.connection() as conn:
            conn.run("DELETE FROM ckpt_tenant_key WHERE tenant_id = CAST(:t AS uuid)", t=tenant_id)
        self._keys.forget(tenant_id)

    # ---------- Serialisation ----------

    def _seal(self, thread_id: str, value: Any, place: str) -> tuple[str, bytes]:
        kind, plaintext = self.serde.dumps_typed(value)
        if self._guard is not None and not self._guard(thread_id, plaintext):
            raise PlaintextRefusedError("checkpoint content refused by the guard")
        return kind, self._keys.encrypt(self._tenant(thread_id), thread_id, plaintext, place)

    def _open(self, thread_id: str, kind: str, blob: bytes, place: str) -> Any:
        return self.serde.loads_typed(
            (kind, self._keys.decrypt(self._tenant(thread_id), thread_id, blob, place))
        )

    def plaintexts(self, thread_id: str) -> list[bytes]:
        """Every decrypted blob of a thread (checkpoints and writes), serialised: for at-rest scans."""
        out: list[bytes] = []
        for item in self.list({"configurable": {"thread_id": thread_id}}):
            out.append(self.serde.dumps_typed(item.checkpoint)[1])
            out.append(json.dumps(item.metadata).encode())
            out.extend(self.serde.dumps_typed(value)[1] for _, _, value in item.pending_writes or [])
        return out

    # ---------- BaseCheckpointSaver ----------

    def put(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        configurable = config["configurable"]
        thread_id = str(configurable["thread_id"])
        ns = str(configurable.get("checkpoint_ns", ""))
        merged = metadata_check.check(get_checkpoint_metadata(config, metadata))
        segment = segment_of(config)
        kind, blob = self._seal(thread_id, checkpoint, f"c|{ns}|{checkpoint['id']}")
        with self._pool.connection() as conn:
            conn.run("START TRANSACTION")
            try:
                conn.run(
                    "INSERT INTO ckpt_checkpoint (thread_id, checkpoint_ns, checkpoint_id, "
                    "parent_checkpoint_id, "
                    "type, payload, metadata) VALUES (CAST(:t AS uuid), :ns, :id, :parent, :k, :p, CAST(:m "
                    "AS jsonb)) "
                    "ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id) DO UPDATE SET "
                    "type = EXCLUDED.type, payload = EXCLUDED.payload, metadata = EXCLUDED.metadata",
                    t=thread_id,
                    ns=ns,
                    id=checkpoint["id"],
                    parent=configurable.get("checkpoint_id"),
                    k=kind,
                    p=blob,
                    m=json.dumps(merged),
                )
                if not conn.run(_FENCE, t=thread_id, s=segment):
                    raise CheckpointFencedError("checkpoint write refused by the segment fence")
                conn.run("COMMIT")
            except Exception:
                conn.run("ROLLBACK")
                raise
        return {
            "configurable": {"thread_id": thread_id, "checkpoint_ns": ns, "checkpoint_id": checkpoint["id"]}
        }

    def put_writes(
        self,
        config: RunnableConfig,
        writes: Sequence[tuple[str, Any]],
        task_id: str,
        task_path: str = "",
    ) -> None:
        configurable = config["configurable"]
        thread_id = str(configurable["thread_id"])
        ns = str(configurable.get("checkpoint_ns", ""))
        checkpoint_id = str(configurable["checkpoint_id"])
        segment = segment_of(config)
        sealed = [
            (
                WRITES_IDX_MAP.get(channel, idx),
                channel,
                *self._seal(
                    thread_id,
                    value,
                    f"w|{ns}|{checkpoint_id}|{task_id}|{WRITES_IDX_MAP.get(channel, idx)}|{channel}",
                ),
            )
            for idx, (channel, value) in enumerate(writes)
        ]
        with self._pool.connection() as conn:
            conn.run("START TRANSACTION")
            try:
                if not conn.run(_FENCE, t=thread_id, s=segment):
                    raise CheckpointFencedError("checkpoint write refused by the segment fence")
                for idx, channel, kind, blob in sealed:
                    conn.run(
                        _WRITE_SPECIAL if idx < 0 else _WRITE,
                        t=thread_id,
                        ns=ns,
                        c=checkpoint_id,
                        task=task_id,
                        idx=idx,
                        ch=channel,
                        k=kind,
                        p=blob,
                        path=task_path,
                    )
                conn.run("COMMIT")
            except Exception:
                conn.run("ROLLBACK")
                raise

    def get_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        configurable = config["configurable"]
        thread_id = str(configurable["thread_id"])
        ns = str(configurable.get("checkpoint_ns", ""))
        checkpoint_id = get_checkpoint_id(config)
        with self._pool.connection() as conn:
            if checkpoint_id:
                rows = conn.run(
                    "SELECT checkpoint_id, parent_checkpoint_id, type, payload, metadata::text FROM "
                    "ckpt_checkpoint "
                    "WHERE thread_id = CAST(:t AS uuid) AND checkpoint_ns = :ns AND checkpoint_id = :id",
                    t=thread_id,
                    ns=ns,
                    id=checkpoint_id,
                )
            else:
                rows = conn.run(
                    "SELECT checkpoint_id, parent_checkpoint_id, type, payload, metadata::text FROM "
                    "ckpt_checkpoint "
                    "WHERE thread_id = CAST(:t AS uuid) AND checkpoint_ns = :ns ORDER BY checkpoint_id "
                    "DESC LIMIT 1",
                    t=thread_id,
                    ns=ns,
                )
        if not rows:
            return None
        return self._tuple(thread_id, ns, rows[0])

    def _tuple(self, thread_id: str, ns: str, row: list[Any]) -> CheckpointTuple:
        checkpoint_id, parent_id, kind, payload, meta = row
        with self._pool.connection() as conn:
            writes = conn.run(
                "SELECT task_id, channel, type, payload, task_path, idx FROM ckpt_write WHERE thread_id = "
                "CAST(:t AS uuid) "
                "AND checkpoint_ns = :ns AND checkpoint_id = :c",
                t=thread_id,
                ns=ns,
                c=checkpoint_id,
            )
        writes.sort(key=lambda w: (w[4], w[0], w[5]))
        return CheckpointTuple(
            config={
                "configurable": {"thread_id": thread_id, "checkpoint_ns": ns, "checkpoint_id": checkpoint_id}
            },
            checkpoint=self._open(thread_id, kind, bytes(payload), f"c|{ns}|{checkpoint_id}"),
            metadata=json.loads(meta),
            parent_config=(
                {"configurable": {"thread_id": thread_id, "checkpoint_ns": ns, "checkpoint_id": parent_id}}
                if parent_id
                else None
            ),
            pending_writes=[
                (
                    w[0],
                    w[1],
                    self._open(thread_id, w[2], bytes(w[3]), f"w|{ns}|{checkpoint_id}|{w[0]}|{w[5]}|{w[1]}"),
                )
                for w in writes
            ],
        )

    def list(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,  # noqa: A002 - LangGraph's signature
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> Iterator[CheckpointTuple]:
        if config is None:
            return iter(())
        configurable = config["configurable"]
        thread_id = str(configurable["thread_id"])
        ns = configurable.get("checkpoint_ns")
        sql = (
            "SELECT checkpoint_id, parent_checkpoint_id, type, payload, metadata::text, checkpoint_ns "
            "FROM ckpt_checkpoint WHERE thread_id = CAST(:t AS uuid)"
        )
        params: dict[str, Any] = {"t": thread_id}
        if ns is not None:
            sql += " AND checkpoint_ns = :ns"
            params["ns"] = ns
        if filter:
            sql += " AND metadata @> CAST(:f AS jsonb)"
            params["f"] = json.dumps(filter)
        if before is not None and get_checkpoint_id(before):
            sql += " AND checkpoint_id < :b"
            params["b"] = get_checkpoint_id(before)
        sql += " ORDER BY checkpoint_id DESC"
        if limit is not None:
            sql += " LIMIT :l"
            params["l"] = int(limit)
        with self._pool.connection() as conn:
            rows = conn.run(sql, **params)
        return iter([self._tuple(thread_id, str(r[5]), r[:5]) for r in rows])

    def delete_thread(self, thread_id: str, segment: int | None = None) -> None:
        with self._pool.connection() as conn:
            if segment is None:
                conn.run("DELETE FROM ckpt_thread WHERE thread_id = CAST(:t AS uuid)", t=thread_id)
            elif not conn.run(
                "DELETE FROM ckpt_thread WHERE thread_id = CAST(:t AS uuid) AND segment = :s "
                "AND NOT stopped AND closed_at IS NULL RETURNING thread_id",
                t=thread_id,
                s=int(segment),
            ):
                raise CheckpointFencedError("thread delete refused by the segment fence")
        self._tenants.pop(thread_id, None)

    def get_next_version(self, current: str | None, channel: None) -> str:
        if current is None:
            current_v = 0
        elif isinstance(current, int):
            current_v = current
        else:
            current_v = int(current.split(".")[0])
        return f"{current_v + 1:032}.{random.random():016}"  # noqa: S311 - tie-breaker, not security

    # ---------- Async (wrappers; graphs run synchronously in worker threads) ----------

    async def aget_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        return await asyncio.to_thread(self.get_tuple, config)

    async def alist(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,  # noqa: A002
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> AsyncIterator[CheckpointTuple]:
        for item in await asyncio.to_thread(
            lambda: list(self.list(config, filter=filter, before=before, limit=limit))
        ):
            yield item

    async def aput(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        return await asyncio.to_thread(self.put, config, checkpoint, metadata, new_versions)

    async def aput_writes(
        self, config: RunnableConfig, writes: Sequence[tuple[str, Any]], task_id: str, task_path: str = ""
    ) -> None:
        await asyncio.to_thread(self.put_writes, config, writes, task_id, task_path)

    async def adelete_thread(self, thread_id: str) -> None:
        await asyncio.to_thread(self.delete_thread, thread_id)
