"""Token-at-rest scan (ADR-0018 revs 3-4): after real runs on PostgreSQL, no OBO token (nor its
signature) is in any checkpoint table, including metadata and writes; and a run-start path that
tried to put a token into ``configurable`` is refused by the identifiers-only metadata check."""

from __future__ import annotations

import uuid
from collections.abc import Iterator

import pytest
from support.harness import Harness
from support.postgres import Postgres, plaintext_dump, plant_control, table_dump
from support.world import World, build_world

from psc_ai_orchestrator.checkpoint.crypto import LocalKek
from psc_ai_orchestrator.checkpoint.metadata import MetadataNotIdentifiersError
from psc_ai_orchestrator.checkpoint.saver import Pool, PostgresCheckpointSaver
from psc_ai_orchestrator.graphs.common import RunContext


@pytest.fixture
def harness(postgres: Postgres) -> Iterator[tuple[World, Harness]]:
    world = build_world()
    pool = Pool(postgres.service, 2)
    kek = LocalKek(LocalKek.generate())
    h = Harness(world, saver_factory=lambda guard: PostgresCheckpointSaver(pool, kek, plaintext_guard=guard))
    yield world, h
    h.close()
    pool.close()


def _scan_plaintext(postgres: Postgres, saver: object, tokens: list[str], threads: list[str]) -> list[str]:
    """Decrypted checkpoints and writes of every thread, with a planted positive control."""
    marker = tokens[0]
    control = plant_control(saver, marker)
    plain = plaintext_dump(postgres, saver, [*threads, control])
    assert marker in plain.pop(control), "the plaintext scan cannot see a planted token"
    return [
        thread for thread, text in plain.items() for t in tokens if t in text or t.rsplit(".", 1)[1] in text
    ]


def _scan(postgres: Postgres, tokens: list[str]) -> list[str]:
    dump = table_dump(postgres)
    assert set(dump) >= {"ckpt_checkpoint", "ckpt_write", "ckpt_thread", "ckpt_tenant_key"}
    found = []
    for table, rows in dump.items():
        for row in rows:
            for token in tokens:
                if token in row or token.rsplit(".", 1)[1] in row or token.split(".")[1] in row:
                    found.append(table)
    return found


def test_no_token_at_rest_after_runs(harness: tuple[World, Harness], postgres: Postgres) -> None:
    world, h = harness
    evidence = [
        e.evidence_id
        for e in world.core.evidence.values()
        if e.assessment_id == world.a.version.assessment_id
    ]
    run, handle = h.start(world.a, "validation_gaps", {"evidenceIds": ",".join(evidence)})
    assert handle.status == "interrupted"
    h.resume(run)
    h.start(world.a, "verification", subject="SDS-1.3")
    assert world.core.issued_tokens
    assert _scan(postgres, world.core.issued_tokens) == []
    threads = list(world.core.runs)
    assert _scan_plaintext(postgres, h.saver, world.core.issued_tokens, threads) == []


def test_a_token_smuggled_into_configurable_never_reaches_the_metadata_column(
    harness: tuple[World, Harness], postgres: Postgres
) -> None:
    world, h = harness
    core = world.core
    run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
    token = core.mint(run)
    h.saver.register_thread(
        run.thread_id, world.a.tenant_id, "validation_gaps", "0.1.0", world.a.version.version_id
    )
    compiled = h.manager._compiled[("validation_gaps", "0.1.0")]
    ctx = RunContext(
        thread_id=run.thread_id,
        tenant_id=world.a.tenant_id,
        assessment_version_id=world.a.version.version_id,
        graph="validation_gaps",
        graph_version="0.1.0",
        tools=h.tools,
        gateway=h.gateway,
        tokens=h.tokens,
    )
    # A faulty run-start path: the token as a configurable string, which LangGraph copies into
    # checkpoint metadata (ADR-0018 rev 4). The saver must refuse it before anything is written.
    config = {"configurable": {"thread_id": run.thread_id, "obo_token": token, "graph_version": "0.1.0"}}
    with pytest.raises(Exception) as raised:  # noqa: B017 - the type is asserted after the scan
        compiled.invoke({"inputEvidence": []}, config, context=ctx, durability="sync")
    assert _scan(postgres, [token]) == [], "the token is at rest"
    assert isinstance(raised.value, MetadataNotIdentifiersError)
    assert str(uuid.UUID(run.thread_id)) == run.thread_id
