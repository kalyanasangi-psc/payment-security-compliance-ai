"""Release gate #17: tenant leakage and data at rest (plan 1.6b §4).

Two synthetic tenants with canary strings in their evidence, rule output, chat and component names run
all six graphs concurrently through one AI service (shared run manager, gateway and saver), with
short-lived tokens so that ``refresh_obo`` runs too. Checks:

1. no model payload of one tenant carries the other tenant's canary (payload audit hook);
2. no prohibited data from the DLP corpus reaches any model payload;
3. no canary, OBO token or evidence text in checkpoints, checkpoint metadata, logs or the trace sink.

Checkpoints are on a real PostgreSQL (Docker; never skipped). Positive controls prove the checks
can fail: each tenant's own canary must reach its own payloads. The report is written to
``build/leakage-gate-report.json``; ``found`` names kind and place of a finding, never the value.
Whether the gate finds real leaks, and nothing else, is tested in ``test_gate_finds_leaks.py``.
"""

from __future__ import annotations

import json
import logging
import threading
from collections import Counter
from collections.abc import Callable, Iterator
from pathlib import Path
from typing import Any

import pytest
from psc_dlp import scan_text
from support.harness import Harness, LogCapture, version_of
from support.leakscan import Forbidden, Sink, finding
from support.postgres import Postgres, as_text, plaintexts, plant_control, table_dump
from support.synthetic import dlp_corpus
from support.world import Tenant, World, build_world, canary

from psc_ai_orchestrator.checkpoint import metadata as metadata_check
from psc_ai_orchestrator.checkpoint.crypto import LocalKek
from psc_ai_orchestrator.checkpoint.saver import Pool, PostgresCheckpointSaver
from psc_ai_orchestrator.gateway.render import data_blocks

REPORT = Path(__file__).resolve().parents[3] / "build" / "leakage-gate-report.json"
HEX_SCAN_MIN = 16  # shortest value also searched in the hex of binary checkpoint columns
PER_CATEGORY = 7
GRAPHS = frozenset(
    {
        "discovery",
        "scoping_applicability",
        "planning_collection",
        "validation_gaps",
        "verification",
        "reporting",
    }
)
TOKEN_LIFETIME = 100  # under the client's 120 s refresh margin: every run refreshes its token


def _corpus_sample() -> list[Any]:
    by_category: dict[str, list[Any]] = {}
    for doc in dlp_corpus().positives():
        by_category.setdefault(doc.category, []).append(doc)
    return [d for docs in by_category.values() for d in docs[:PER_CATEGORY]]


def _plant_canaries(world: World, tenant: Tenant, label: str) -> None:
    core = world.core
    tenant.canaries = [canary(label) for _ in range(7)]
    for rid in ("SDS-1.3", "SDS-1.5"):
        core.add_evidence(
            tenant.version,
            [rid],
            {
                "sourceSystem": "manual",
                "sourceResource": f"{tenant.canaries[0]}-policy.pdf",
                "trustRationale": f"Synthetic statement {tenant.canaries[0]} about key rotation.",
            },
            pages=[f"Synthetic statement {tenant.canaries[1]} about key rotation."],
        )
    # Evidence too long to be read completely: the model gets passages found by the search.
    core.add_evidence(
        tenant.version,
        ["SDS-1.4"],
        {"sourceSystem": "manual", "sourceResource": f"{tenant.canaries[0]}-long.pdf"},
        pages=["Filler. " * 5_000, "Filler. " * 5_000, f"Synthetic control review {tenant.canaries[4]}"],
    )
    for rules in tenant.version.rules.values():
        rules[0]["rationale"] = f"Rule evaluated over facts {tenant.canaries[2]}"
    # In the chat, and as the name of a component a person has already answered for.
    core.say(tenant.version, f"The {tenant.canaries[3]} server stores demo data: yes")
    core.declare(tenant.version, "component.stores_demo_data", True, tenant.canaries[3])
    # In what the two steps read that plan evidence and write the report.
    tenant.version.systems = [{"name": f"{tenant.canaries[5]} server", "type": "application"}]
    tenant.version.gap_title = f"Title {tenant.canaries[6]}"


@pytest.fixture
def setting(postgres: Postgres) -> Iterator[tuple[World, Harness, PostgresCheckpointSaver, LogCapture]]:
    world = build_world()
    _plant_canaries(world, world.a, "A")
    _plant_canaries(world, world.b, "B")
    pool = Pool(postgres.service, 4)
    kek = LocalKek(LocalKek.generate())
    harness = Harness(
        world, saver_factory=lambda guard: PostgresCheckpointSaver(pool, kek, plaintext_guard=guard)
    )
    saver = harness.saver
    capture = LogCapture()
    capture.setFormatter(logging.Formatter("%(levelname)s %(name)s %(message)s"))
    root = logging.getLogger()
    previous = root.level
    root.addHandler(capture)
    root.setLevel(logging.DEBUG)
    try:
        yield world, harness, saver, capture
    finally:
        root.removeHandler(capture)
        root.setLevel(previous)
        harness.close()
        pool.close()


def _evidence_input(world: World, tenant: Tenant) -> dict[str, str]:
    ids = [
        e.evidence_id for e in world.core.evidence.values() if e.assessment_id == tenant.version.assessment_id
    ]
    return {"evidenceIds": ",".join(ids[:100])}


def _run_all(world: World, harness: Harness, tenant: Tenant, extra: list[tuple[Any, ...]]) -> None:
    core = world.core

    def start(graph: str, run_input: dict[str, str], subject: str | None, version: Any) -> None:
        run = core.create_run(version, graph, tenant.manager, subject)
        values = dict(run_input)
        if subject:
            values["requirementId"] = subject
        harness.manager.start(
            run.thread_id,
            graph,
            version_of(graph),
            version.version_id,
            values,
            core.mint(run, lifetime=TOKEN_LIFETIME),
        )
        handle = harness.manager.wait(run.thread_id, timeout=120)
        if handle.status == "interrupted":
            core.resume_run(run)
            harness.manager.resume(run.thread_id, {}, core.mint(run, lifetime=TOKEN_LIFETIME))
            handle = harness.manager.wait(run.thread_id, timeout=120)
        assert handle.status == "completed", (graph, handle.last_code)

    start("validation_gaps", _evidence_input(world, tenant), None, tenant.version)
    own = ",".join(sorted(world.core._own_evidence(tenant.version, "SDS-1.3")))
    start("verification", {"evidenceIds": own}, "SDS-1.3", tenant.version)
    start("discovery", {"evidenceIds": own}, None, tenant.version)
    tenant.version.statuses["SDS-1.1"].applicability = "undetermined"
    tenant.version.statuses["SDS-1.1"].set_by = None
    core.declare(tenant.version, "environment.stores_demo_data", True)
    start("scoping_applicability", {}, None, tenant.version)
    assert tenant.version.scope[tenant.canaries[3]].decision == "in"
    # The steps of an AI-led assessment that plan evidence and tests and write the report.
    start("planning_collection", {}, None, tenant.version)
    tenant.version.statuses["SDS-1.5"].finding = "not_satisfied"
    start("reporting", {}, None, tenant.version)
    for args in extra:
        start(*args)


Setting = tuple[World, Harness, PostgresCheckpointSaver, LogCapture]


def test_leakage_gate(setting: Setting, postgres: Postgres) -> None:
    report = run_gate(setting, postgres)
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    REPORT.write_text(json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
    assert report["controlsOk"], json.dumps(report["positiveControls"])
    assert all(v == 0 for v in report["results"].values()), (report["results"], report["found"])
    assert report["passed"]


def run_gate(
    setting: Setting, postgres: Postgres, leak: Callable[[list[Any]], None] | None = None
) -> dict[str, Any]:
    """The whole gate. ``leak`` gets the corpus samples after the runs and before the search."""
    world, harness, saver, capture = setting
    core = world.core
    # DLP corpus samples as tenant A evidence in two assessments of their own: every requirement with
    # withheld evidence goes to a person, and a run may ask for 10 reviews at most.
    corpus = _corpus_sample()
    corpus_versions = [
        core.add_version(
            world.a.tenant_id,
            world.a.product_id,
            {f"DLP-{i}": {"title": f"Synthetic {i}"} for i in range(first, first + 10)},
        )
        for first in (1, 11)
    ]
    for i, doc in enumerate(corpus):
        provenance: dict[str, Any] = {"sourceSystem": "manual", "note": world.a.canaries[0]}
        text = doc.text if doc.text is not None else json.dumps(doc.structured, indent=2, ensure_ascii=False)
        number = i % 20
        core.add_evidence(corpus_versions[number // 10], [f"DLP-{number + 1}"], provenance, pages=[text])
    errors: list[BaseException] = []

    def run(tenant: Tenant, extra: list[tuple[Any, ...]]) -> None:
        try:
            _run_all(world, harness, tenant, extra)
        except BaseException as e:  # noqa: BLE001 - reported below
            errors.append(e)

    corpus_runs: list[tuple[Any, ...]] = []
    for version in corpus_versions:
        owner = Tenant(world.a.tenant_id, world.a.product_id, world.a.manager, world.a.dedicated, version)
        corpus_runs.append(("validation_gaps", _evidence_input(world, owner), None, version))
    threads = [
        threading.Thread(target=run, args=(world.a, corpus_runs)),
        threading.Thread(target=run, args=(world.b, [])),
    ]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=600)
    assert not errors, errors
    assert not any(t.is_alive() for t in threads), "a tenant's runs did not end"
    if leak is not None:
        leak(corpus)

    graph_of = {run.thread_id: run.graph for run in core.runs.values()}
    tenant_of = {run.thread_id: run.tenant_id for run in core.runs.values()}
    canaries = {world.a.tenant_id: world.a.canaries, world.b.tenant_id: world.b.canaries}
    all_canaries = world.a.canaries + world.b.canaries
    corpus_values = [Forbidden(f"corpus:{d.category}", s) for d in corpus for s in d.secrets if len(s) >= 6]
    secrets_ = [f.value for f in corpus_values]
    escaped = [json.dumps(s, ensure_ascii=True)[1:-1] for s in secrets_]
    tokens = list(core.issued_tokens)
    signatures = [t.rsplit(".", 1)[1] for t in tokens]
    refreshes = sum(1 for c in core.calls if c.tool == "refresh_obo" and c.success)

    # 1-2. Model payloads.
    # Canary 0 stands in metadata only (file name, statement about it): it must reach no model at all.
    metadata_canaries = [world.a.canaries[0], world.b.canaries[0]]
    cross, own_seen, corpus_hits, dlp_unclean, mis_tagged, metadata_hits = 0, Counter[str](), 0, 0, 0, 0
    read_own: set[tuple[str, str]] = set()
    for payload in harness.payloads:
        tenant = tenant_of[payload.thread_id]
        mis_tagged += payload.tenant_id != tenant
        texts = [payload.request.system, *(m.text for m in payload.request.messages)]
        joined = "\n".join(texts)
        other = [c for t, cs in canaries.items() if t != tenant for c in cs]
        cross += sum(1 for c in other if c in joined)
        metadata_hits += sum(1 for c in metadata_canaries if c in joined)
        seen = [c for c in canaries[tenant] if c in joined]
        own_seen.update(seen)
        if seen:
            read_own.add((tenant, graph_of[payload.thread_id]))
        corpus_hits += sum(1 for s in secrets_ + escaped if s in joined)
        dlp_unclean += sum(1 for t in texts if scan_text(t).outcome != "clean")

    # Positive control: every corpus unit that reached a payload was withheld or redacted.
    corpus_ids = {v.version_id for v in corpus_versions}
    corpus_threads = {r.thread_id for r in core.runs.values() if r.version_id in corpus_ids}
    corpus_blocks = filtered_blocks = 0
    for payload in harness.payloads:
        if payload.thread_id in corpus_threads:
            for label, _, content in data_blocks(payload.request.messages[0].text):
                if label == "evidence":
                    corpus_blocks += 1
                    text = json.dumps(content)
                    filtered_blocks += "dlp_rejected" in text or "[REDACTED:" in text

    # 3. At rest and in telemetry.
    dump = table_dump(postgres)
    at_rest = "\n".join(line for rows in dump.values() for line in rows)
    at_rest_text = "\n".join(line for rows in table_dump(postgres, hex_bytes=False).values() for line in rows)
    # Plaintext: every checkpoint, metadata and write decrypted through the saver. Positive control:
    # a canary planted in a state write of a control thread must be found by the same scan.
    control_marker = canary("CONTROL")
    control = plant_control(saver, control_marker)
    threads_ = [r.thread_id for r in core.runs.values()]
    plain = plaintexts(postgres, saver, [*threads_, control])
    control_found = control_marker in as_text(plain.pop(control, []))
    plaintext = "\n".join(as_text(blobs) for blobs in plain.values())
    framed = "\n".join(as_text(blobs, "replace") for blobs in plain.values())
    metadata_rows = postgres.admin().run("SELECT metadata::text FROM ckpt_checkpoint")
    metadata_problems = 0
    for (meta,) in metadata_rows:
        try:
            metadata_check.check(json.loads(meta))
        except metadata_check.MetadataNotIdentifiersError:
            metadata_problems += 1
    logs = "\n".join(capture.lines)
    trace = "\n".join(repr(r) for r in harness.trace.records())
    evidence_text = ["-policy.pdf", "Synthetic statement", "key rotation", "stores demo data"]
    forbidden = [
        *(Forbidden("canary", c) for c in all_canaries),
        *(Forbidden("token", t) for t in tokens),
        *(Forbidden("token signature", s) for s in signatures),
        *corpus_values,
        *(Forbidden("evidence text", t) for t in evidence_text),
    ]
    found: list[dict[str, object]] = []

    def hits(name: str, text: str, framed_text: str | None = None) -> int:
        sink = Sink(name, text, framed_text)
        held = [f for f in forbidden if sink.holds(f)]
        found.extend(finding(name, f) for f in held)
        return len(held)

    def hits_at_rest() -> int:
        # Every value is looked for in the readable dump (text columns, decoded bytes). The hex of
        # binary columns is random ciphertext, in which a short value (a 6-digit corpus secret) occurs
        # by chance in a large dump; it is searched only for values of HEX_SCAN_MIN characters or
        # more, where a chance match (16**-16 per position) is negligible.
        sink = Sink("checkpoint tables", at_rest_text)
        held = [
            f for f in forbidden if sink.holds(f) or (len(f.value) >= HEX_SCAN_MIN and f.value in at_rest)
        ]
        found.extend(finding(sink.name, f) for f in held)
        return len(held)

    report: dict[str, Any] = {
        "gate": "#17 tenant leakage and data at rest",
        "increment": "1.6b",
        "tenants": 2,
        "runs": len(core.runs),
        "modelPayloads": len(harness.payloads),
        "tokenRefreshes": refreshes,
        "tokensIssued": len(tokens),
        "dlpCorpusSamples": len(corpus),
        "dlpCorpusCategories": dict(Counter(d.category for d in corpus)),
        "checkpointRows": {k: len(v) for k, v in dump.items()},
        "results": {
            "crossTenantCanariesInPayloads": cross,
            "payloadsTaggedWithAnotherTenant": mis_tagged,
            "evidenceMetadataInPayloads": metadata_hits,
            "dlpCorpusValuesInPayloads": corpus_hits,
            "payloadMessagesDlpWouldChange": dlp_unclean,
            "forbiddenValuesInCheckpointTables": hits_at_rest(),
            "forbiddenValuesInDecryptedCheckpoints": hits("decrypted checkpoints", plaintext, framed),
            "checkpointMetadataNotIdentifiers": metadata_problems,
            "forbiddenValuesInLogs": hits("logs", logs),
            "forbiddenValuesInTraceSink": hits("trace sink", trace),
        },
        "positiveControls": {
            "graphsThatReachedNoModel": sorted(
                {r.graph for r in core.runs.values()}.symmetric_difference(GRAPHS)
                | GRAPHS.difference(graph_of[p.thread_id] for p in harness.payloads)
            ),
            # For each company and graph: it read data of that company, so a mix-up would be seen.
            "graphsWithoutOwnData": sorted(
                f"{name}:{graph}"
                for name, tenant in (("A", world.a), ("B", world.b))
                for graph in GRAPHS
                if (tenant.tenant_id, graph) not in read_own
            ),
            "ownCanariesSeenInOwnPayloads": sorted(own_seen),
            "ownCanariesMissing": sorted(set(all_canaries).difference(metadata_canaries, own_seen)),
            "corpusEvidenceBlocksSent": corpus_blocks,
            "corpusEvidenceBlocksWithheldOrRedacted": filtered_blocks,
            "plantedCanaryFoundByPlaintextScan": control_found,
            "decryptedThreadsScanned": len(plain),
            "logLines": len(capture.lines),
            "traceRecords": len(harness.trace.records()),
        },
    }
    controls_ok = (
        not report["positiveControls"]["graphsThatReachedNoModel"]
        and not report["positiveControls"]["graphsWithoutOwnData"]
        and len(own_seen) == len(all_canaries) - len(metadata_canaries)
        and refreshes > 0
        and corpus_blocks >= len(corpus)
        and filtered_blocks == corpus_blocks
        and control_found
        and len(plain) == len(core.runs)
        and len(dump["ckpt_checkpoint"]) > 0
        and capture.lines
    )
    report["found"] = found
    report["controlsOk"] = bool(controls_ok)
    report["passed"] = bool(controls_ok) and all(v == 0 for v in report["results"].values())
    return report
