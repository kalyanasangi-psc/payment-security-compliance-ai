"""PostgreSQL checkpoint saver: separate role, AES-256-GCM per tenant, identifiers-only metadata,
crypto-shred and 30-day purge (ADR-0003; LLD §5.2). Real PostgreSQL in Docker (never skipped)."""

from __future__ import annotations

import json
import uuid
from collections.abc import Iterator
from typing import Any

import pg8000.native
import pytest
from support.harness import Harness
from support.postgres import Postgres
from support.world import build_world

from psc_ai_orchestrator.checkpoint import metadata
from psc_ai_orchestrator.checkpoint.crypto import CryptoError, KeyRing, LocalKek
from psc_ai_orchestrator.checkpoint.saver import Pool, PostgresCheckpointSaver, ThreadExistsError


@pytest.fixture
def saver(postgres: Postgres) -> Iterator[PostgresCheckpointSaver]:
    pool = Pool(postgres.service, 2)
    yield PostgresCheckpointSaver(pool, LocalKek(LocalKek.generate()))
    pool.close()


def _thread(saver: PostgresCheckpointSaver, tenant: str | None = None) -> tuple[str, str]:
    thread, tenant = str(uuid.uuid4()), tenant or str(uuid.uuid4())
    saver.register_thread(thread, tenant, "validation_gaps", "0.1.0", str(uuid.uuid4()))
    return thread, tenant


def _checkpoint(marker: str) -> dict[str, Any]:
    return {
        "v": 4,
        "id": str(uuid.uuid1()),
        "ts": "2026-12-09T00:00:00+00:00",
        "channel_values": {"proposals": [marker]},
        "channel_versions": {"proposals": 1},
        "versions_seen": {},
        "updated_channels": None,
    }


def _config(thread: str, **extra: object) -> dict[str, Any]:
    return {"configurable": {"thread_id": thread, "checkpoint_ns": "", **extra}}


def test_the_service_role_has_dml_only(postgres: Postgres) -> None:
    conn = postgres.service()
    try:
        with pytest.raises(pg8000.native.DatabaseError):
            conn.run("CREATE TABLE intruder (a int)")
        with pytest.raises(pg8000.native.DatabaseError):
            conn.run("DROP TABLE ckpt_checkpoint")
    finally:
        conn.close()


def test_blobs_are_encrypted_and_round_trip(saver: PostgresCheckpointSaver, postgres: Postgres) -> None:
    thread, _ = _thread(saver)
    marker = "marker-" + uuid.uuid4().hex
    cp = _checkpoint(marker)
    config = saver.put(_config(thread), cp, {"source": "loop", "step": 1, "parents": {}}, {})  # type: ignore[arg-type]
    saver.put_writes(config, [("proposals", [marker])], "task-1")  # type: ignore[arg-type]
    admin = postgres.admin()
    rows = admin.run("SELECT payload FROM ckpt_checkpoint UNION ALL SELECT payload FROM ckpt_write")
    admin.close()
    assert rows and all(marker.encode() not in bytes(r[0]) for r in rows)
    loaded = saver.get_tuple(_config(thread))  # type: ignore[arg-type]
    assert loaded is not None
    assert loaded.checkpoint["channel_values"]["proposals"] == [marker]
    assert loaded.pending_writes[0][2] == [marker]
    assert loaded.metadata == {"source": "loop", "step": 1, "parents": {}}


def test_a_blob_moved_to_another_thread_or_tenant_does_not_decrypt(
    saver: PostgresCheckpointSaver, postgres: Postgres
) -> None:
    thread_a, tenant = _thread(saver)
    thread_b, _ = _thread(saver, tenant)  # same tenant, other thread
    thread_c, _ = _thread(saver)  # other tenant
    saver.put(_config(thread_a), _checkpoint("x"), {"source": "loop", "step": 1}, {})  # type: ignore[arg-type]
    admin = postgres.admin()
    for target in (thread_b, thread_c):
        admin.run(
            "INSERT INTO ckpt_checkpoint (thread_id, checkpoint_ns, checkpoint_id, type, payload, metadata) "
            "SELECT CAST(:t AS uuid), checkpoint_ns, checkpoint_id, type, payload, metadata "
            "FROM ckpt_checkpoint "
            "WHERE thread_id = CAST(:s AS uuid)",
            t=target,
            s=thread_a,
        )
    admin.close()
    for target in (thread_b, thread_c):
        with pytest.raises(CryptoError):
            saver.get_tuple(_config(target))  # type: ignore[arg-type]


def test_metadata_must_hold_identifiers_only(saver: PostgresCheckpointSaver, postgres: Postgres) -> None:
    thread, _ = _thread(saver)
    for bad in (
        {"source": "loop", "step": 1, "note": "free text"},
        {"source": "loop", "step": 1, "assessment_version_id": "not a uuid"},
        {"source": "loop", "step": 1, "graph_version": "0.1.0 and more"},
        {"source": "magic", "step": 1},
    ):
        with pytest.raises(metadata.MetadataNotIdentifiersError):
            saver.put(_config(thread), _checkpoint("x"), bad, {})  # type: ignore[arg-type]
    # Values LangGraph copies from configurable are checked too.
    with pytest.raises(metadata.MetadataNotIdentifiersError):
        saver.put(
            _config(thread, user_text="Please review"), _checkpoint("x"), {"source": "loop", "step": 1}, {}
        )  # type: ignore[arg-type]
    admin = postgres.admin()
    count = admin.run("SELECT count(*) FROM ckpt_checkpoint WHERE thread_id = CAST(:t AS uuid)", t=thread)
    admin.close()
    assert count == [[0]]


def test_crypto_shred_makes_a_tenants_checkpoints_unreadable(saver: PostgresCheckpointSaver) -> None:
    thread, tenant = _thread(saver)
    saver.put(_config(thread), _checkpoint("x"), {"source": "loop", "step": 1}, {})  # type: ignore[arg-type]
    saver.shred_tenant(tenant)
    with pytest.raises(CryptoError):
        saver.get_tuple(_config(thread))  # type: ignore[arg-type]


def test_purge_removes_threads_after_retention(saver: PostgresCheckpointSaver, postgres: Postgres) -> None:
    old, _ = _thread(saver)
    recent, _ = _thread(saver)
    for thread in (old, recent):
        saver.put(_config(thread), _checkpoint("x"), {"source": "loop", "step": 1}, {})  # type: ignore[arg-type]
    admin = postgres.admin()
    admin.run(
        "UPDATE ckpt_thread SET last_activity_at = now() - interval '31 days' "
        "WHERE thread_id = CAST(:t AS uuid)",
        t=old,
    )
    admin.close()
    assert saver.purge() >= 1
    assert saver.thread(old) is None
    assert saver.thread(recent) is not None
    assert saver.get_tuple(_config(old)) is None  # type: ignore[arg-type]


def test_a_thread_is_registered_once(saver: PostgresCheckpointSaver) -> None:
    thread, tenant = _thread(saver)
    with pytest.raises(ThreadExistsError):
        saver.register_thread(thread, tenant, "validation_gaps", "0.1.0", str(uuid.uuid4()))


def test_data_keys_are_wrapped_by_the_kek_with_the_tenant_bound() -> None:
    kek = LocalKek(LocalKek.generate())
    store: dict[str, bytes] = {}
    ring = KeyRing(kek, store.get, lambda t, w: store.setdefault(t, w))
    tenant, other = str(uuid.uuid4()), str(uuid.uuid4())
    blob = ring.encrypt(tenant, "t1", b"payload")
    assert ring.decrypt(tenant, "t1", blob) == b"payload"
    with pytest.raises(CryptoError):
        ring.decrypt(tenant, "t2", blob)
    with pytest.raises(CryptoError):
        kek.unwrap(other, store[tenant])  # a wrapped key moved to another tenant
    with pytest.raises(CryptoError):
        LocalKek(LocalKek.generate()).unwrap(tenant, store[tenant])


def test_graph_runs_checkpoint_to_postgres_and_resume_after_interrupt(
    saver: PostgresCheckpointSaver, postgres: Postgres
) -> None:
    world = build_world()
    harness = Harness(world, saver=saver)
    try:
        evidence = [
            e.evidence_id
            for e in world.core.evidence.values()
            if e.assessment_id == world.a.version.assessment_id
        ]
        run, handle = harness.start(world.a, "validation_gaps", {"evidenceIds": ",".join(evidence)})
        assert handle.status == "interrupted"  # G16 escalations: waits for Core's resume
        assert harness.resume(run).status == "completed"
        assert world.core.runs[run.thread_id].status == "completed"
    finally:
        harness.close()
    admin = postgres.admin()
    rows = admin.run(
        "SELECT metadata::text FROM ckpt_checkpoint WHERE thread_id = CAST(:t AS uuid)", t=run.thread_id
    )
    admin.close()
    assert rows
    for (meta,) in rows:
        metadata.check(json.loads(meta))
