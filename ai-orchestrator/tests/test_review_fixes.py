"""Security-review fixes (1.6b): production refusals, completeness of Validation & Gaps, model
tool-request bounds, verification failures, budgets, token verification and peer policy."""

from __future__ import annotations

import os
import threading
import uuid
from pathlib import Path
from typing import Any

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import serialization
from support.fake_core import FakeCoreError
from support.harness import Harness
from support.pki import CORE_SUBJECT, TestCa
from support.world import World, build_world

from psc_ai_orchestrator import testing
from psc_ai_orchestrator.gateway.budget import BudgetLedger, Budgets, Reserved
from psc_ai_orchestrator.gateway.schemas import ToolRequest
from psc_ai_orchestrator.graphs.common import Limits, LocalRefusalError, model_arguments
from psc_ai_orchestrator.runtime import config as config_module
from psc_ai_orchestrator.runtime.runs import RunRefusedError, accept_token
from psc_ai_orchestrator.server import PeerPolicy, build_service
from psc_ai_orchestrator.tokens import load_verification_keys


def _calls(world: World, thread: str, tool: str) -> list[Any]:
    run = world.core.runs[thread]
    return [c for c in world.core.calls if c.run_id == run.run_id and c.tool == tool and c.success]


# ---------- 1, 9: production refusals ----------


def _config(tmp_path: Path, profile: str, **checkpoints: str) -> config_module.Config:
    ca = TestCa()
    ca.write(tmp_path, "ca")
    ca.server().write(tmp_path, "server")
    ca.client("CN=ai-orchestrator,O=PSC Test").write(tmp_path, "ai")
    for name in ("server.key.pem", "ai.key.pem"):
        os.chmod(tmp_path / name, 0o600)
    text = testing.config_text(
        ca=tmp_path / "ca.pem", server_cert=tmp_path / "server.crt.pem",
        server_key=tmp_path / "server.key.pem", client_cert=tmp_path / "ai.crt.pem",
        client_key=tmp_path / "ai.key.pem", core_subject=CORE_SUBJECT, core_host="localhost", core_port=9,
    ).replace('profile = "test"', f'profile = "{profile}"')  # fmt: skip
    if checkpoints:
        body = "\n".join(f'{k} = "{v}"' for k, v in checkpoints.items())
        text = text.replace('[checkpoints]\nmode = "memory"', f"[checkpoints]\n{body}")
    path = tmp_path / "ai.toml"
    path.write_text(text)
    return config_module.Config.model_validate(
        config_module._paths(tmp_path, __import__("tomllib").loads(text))  # noqa: SLF001
    )


def test_production_refuses_the_fake_model_and_has_no_model_until_b03(tmp_path: Path) -> None:
    cfg = _config(tmp_path, "production")
    cfg = cfg.model_copy(update={"core": cfg.core.model_copy(update={"obo_public_key": tmp_path / "ca.pem"})})
    with pytest.raises(config_module.ConfigError, match="fake model"):
        config_module.validate(cfg)
    with pytest.raises(config_module.ConfigError):
        build_service(cfg)  # defence in depth: refused even without config.load()


def test_production_requires_core_s_obo_verification_key(tmp_path: Path) -> None:
    cfg = _config(tmp_path, "production")
    with pytest.raises(config_module.ConfigError, match="obo_public_key"):
        config_module.validate(cfg)


def test_kek_and_password_files_must_be_private(tmp_path: Path) -> None:
    kek = tmp_path / "kek.b64"
    kek.write_text("AAAA")
    password = tmp_path / "pw"
    password.write_text("x")
    os.chmod(password, 0o600)
    os.chmod(kek, 0o644)
    cfg = _config(tmp_path, "test", mode="postgres", kek_file=str(kek), password_file=str(password))
    with pytest.raises(config_module.ConfigError, match="0600"):
        config_module.validate(cfg)
    os.chmod(kek, 0o600)
    config_module.validate(cfg)


def test_a_generated_kek_is_refused_outside_local_and_test(tmp_path: Path) -> None:
    password = tmp_path / "pw"
    password.write_text("x")
    os.chmod(password, 0o600)
    cfg = _config(tmp_path, "production", mode="postgres", password_file=str(password))
    with pytest.raises(config_module.ConfigError):
        config_module.validate(cfg)


# ---------- 2: no silent dropping of requirements ----------


def _big_world(count: int) -> World:
    world = build_world()
    version = world.a.version
    for i in range(1, count + 1):
        rid = f"BIG-{i}"
        version.statuses[rid] = type(version.statuses["SDS-1.1"])()
        version.catalogue[rid] = {**version.catalogue["SDS-1.1"], "shortTitle": rid}
        version.rules[rid] = [
            {"ruleId": f"{rid}-R1", "ruleVersion": "1.0.0", "ruleType": "t", "result": "true"}
        ]
    return world


def test_more_than_100_requirements_are_all_proposed_across_segments() -> None:
    world = _big_world(130)  # 136 requirements with the six SDS ones
    harness = Harness(world, limits=Limits(max_steps=60))
    try:
        run, handle = harness.start(world.a, "validation_gaps")
        segments = 1
        while handle.status == "interrupted":
            assert handle.last_code in ("STEP_LIMIT", "")
            handle = harness.resume(run)
            segments += 1
            assert segments < 10
        assert handle.status == "completed"
        saved = {c.arguments["requirementId"] for c in _calls(world, run.thread_id, "save_draft_finding")}
        assert saved == set(world.a.version.statuses)
        (done,) = _calls(world, run.thread_id, "complete_run")[-1:]
        assert done.arguments["summary"].startswith("Processed 136 of 136 requirements")
    finally:
        harness.close()


def test_a_refusal_mid_run_is_escalated_never_dropped() -> None:
    world = build_world()
    core = world.core
    original = core._tool  # noqa: SLF001

    def refusing(tool: str, run: Any, version: Any, arguments: dict[str, Any]) -> Any:
        if tool == "validate_compliance_rule" and arguments["requirementId"] == "SDS-1.2":
            raise FakeCoreError(404, "NOT_FOUND", "not_found")
        if tool == "save_draft_finding" and arguments["requirementId"] == "SDS-1.5":
            raise FakeCoreError(409, "CONFLICT", "status_human_owned")
        return original(tool, run, version, arguments)

    core._tool = refusing  # type: ignore[method-assign]  # noqa: SLF001
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "validation_gaps")
        reviews = {
            c.arguments["subjectRef"]: c.arguments["reason"]
            for c in _calls(world, run.thread_id, "request_human_review")
        }
        assert "could not be read" in reviews["SDS-1.2"]
        assert "not recorded" in reviews["SDS-1.5"]
        fallback = [
            c
            for c in _calls(world, run.thread_id, "save_draft_finding")
            if c.arguments["requirementId"] == "SDS-1.2"
        ]
        assert fallback[0].arguments["proposedStatus"] == "assessor_review_required"
        assert handle.status == "interrupted"  # escalations: waits for review
        handle = harness.resume(run)
        (done,) = _calls(world, run.thread_id, "complete_run")[-1:]
        assert done.arguments["summary"].startswith("Processed 6 of 6 requirements")
    finally:
        harness.close()


def test_core_run_quota_interrupts_without_advancing() -> None:
    world = build_world()
    harness = Harness(world)
    try:
        run = world.core.create_run(world.a.version, "validation_gaps", world.a.manager)
        run.calls = 487  # three calls left at Core, and the ones kept for the end
        harness.manager.start(
            run.thread_id, "validation_gaps", "0.4.0", world.a.version.version_id, {}, world.core.mint(run)
        )
        handle = harness.manager.wait(run.thread_id)
        assert handle.status == "interrupted" and handle.last_code == "CORE_QUOTA"
        state = harness.manager._compiled[("validation_gaps", "0.4.0")].get_state(
            harness.manager._config(handle, handle.segment)
        )  # noqa: SLF001
        assert state.values["cursor"]["position"] < len(state.values["cursor"]["requirementBatch"])
    finally:
        harness.close()


# ---------- 4: model tool requests ----------


def test_model_tool_requests_are_typed_bounded_and_built_locally() -> None:
    shown = frozenset({"SDS-1.3", "sds-demo", "00000000-0000-4000-8000-000000000001"})
    review = model_arguments(
        ToolRequest(tool="request_human_review", arguments={"reason": "![x](http://a)"}), "SDS-1.3", shown
    )
    assert review == {
        "subjectRef": "SDS-1.3",
        "reason": "The model asked for human review of this requirement.",
    }
    for request, code in [
        (
            ToolRequest(tool="request_human_review", arguments={"subjectRef": "SDS-1.6"}),
            "LOCAL_SUBJECT_NOT_CURRENT",
        ),
        (ToolRequest(tool="get_evidence", arguments={"evidenceId": str(uuid.uuid4())}), "LOCAL_ID_NOT_SHOWN"),
        (
            ToolRequest(tool="get_evidence", arguments={"evidenceId": "x", "tenantId": "y"}),
            "LOCAL_INVALID_ARGUMENTS",
        ),
        (
            ToolRequest(tool="validate_compliance_rule", arguments={"requirementId": "SDS-1.6"}),
            "LOCAL_ID_NOT_SHOWN",
        ),
        (ToolRequest(tool="save_draft_finding", arguments={}), "LOCAL_TOOL_NOT_PERMITTED"),
    ]:
        with pytest.raises(LocalRefusalError) as refused:
            model_arguments(request, "SDS-1.3", shown)
        assert refused.value.code == code
    ok = model_arguments(
        ToolRequest(tool="get_evidence", arguments={"evidenceId": "00000000-0000-4000-8000-000000000001"}),
        "SDS-1.3",
        shown,
    )
    assert ok == {"evidenceId": "00000000-0000-4000-8000-000000000001"}


# ---------- 5: verification ----------


def test_a_refused_verification_result_fails_the_run() -> None:
    world = build_world()
    core = world.core
    original = core._tool  # noqa: SLF001

    def refusing(tool: str, run: Any, version: Any, arguments: dict[str, Any]) -> Any:
        if tool == "propose_verification_result":
            raise FakeCoreError(422, "GUARDRAIL_REJECTED", "guardrail_rejected")
        return original(tool, run, version, arguments)

    core._tool = refusing  # type: ignore[method-assign]  # noqa: SLF001
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "verification", subject="SDS-1.3")
        assert handle.status == "failed" and handle.last_code == "GUARDRAIL_REJECTED"
        assert core.runs[run.thread_id].status == "failed"
    finally:
        harness.close()


# ---------- 8: budgets ----------


def test_budget_reservations_are_atomic_and_settle_conservatively() -> None:
    ledger = BudgetLedger(Budgets(per_run_tokens=1000, per_assessment_tokens=10_000))
    granted: list[Reserved | None] = []
    barrier = threading.Barrier(20)

    def reserve() -> None:
        barrier.wait()
        granted.append(ledger.reserve("t", "a", 100))

    threads = [threading.Thread(target=reserve) for _ in range(20)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    reserved = [g for g in granted if g is not None]
    assert len(reserved) == 10 and ledger.used("t") == 1000
    ledger.settle(reserved[0], 0)  # a call reporting nothing is settled by the caller's estimate,
    assert ledger.used("t") == 900  # never below what the caller passes as actual
    with pytest.raises(ValueError):
        ledger.reserve("t", "a", -1)


def test_missing_usage_is_counted_by_estimate() -> None:
    from psc_ai_orchestrator.gateway.adapters.fake import FakeLlm
    from psc_ai_orchestrator.gateway.gateway import Gateway
    from psc_ai_orchestrator.gateway.prompts import PromptRegistry
    from psc_ai_orchestrator.gateway.schemas import DraftFinding
    from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse, GatewayRequest, Instruction

    class NoUsage:
        model_id = "no-usage"

        def cost_micros(self, input_tokens: int, output_tokens: int) -> int:
            return 0

        def invoke(self, request: AdapterRequest) -> AdapterResponse:
            answer = FakeLlm().invoke(request)
            return AdapterResponse(answer.text, 0, 0, "v")

    ledger = BudgetLedger(Budgets())
    gateway = Gateway(NoUsage(), PromptRegistry(), ledger, sleep=lambda s: None)
    response = gateway.complete(
        GatewayRequest("draft_finding", (Instruction("draft_finding_task"),), "t", "x", "a"), DraftFinding
    )
    assert response.usage_in > 100 and response.usage_out > 10
    assert ledger.used("t") == response.usage_in + response.usage_out


# ---------- LOW: token signature, peer policy, adversarial script ----------


def test_tokens_are_verified_against_core_s_key_when_configured() -> None:
    world = build_world()
    run = world.core.create_run(world.a.version, "validation_gaps", world.a.manager)
    pem = world.core.key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    keys = load_verification_keys(pem)
    accept_token(world.core.mint(run), run.thread_id, __import__("time").time(), keys)
    head, sig = world.core.mint(run).rsplit(".", 1)
    forged = f"{head}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}"
    with pytest.raises(RunRefusedError) as refused:
        accept_token(forged, run.thread_id, __import__("time").time(), keys)
    assert refused.value.code == "INVALID_TOKEN"


def test_peer_policy_requires_the_client_auth_usage() -> None:
    ca = TestCa()
    policy = PeerPolicy(ca.cert, x509.Name.from_rfc4514_string(CORE_SUBJECT))
    assert policy.problem(ca.client(CORE_SUBJECT).der) is None
    server_usage = ca._leaf(CORE_SUBJECT, x509.oid.ExtendedKeyUsageOID.SERVER_AUTH, False)  # noqa: SLF001
    assert policy.problem(server_usage.der) == "no_client_auth_usage"
    assert policy.problem(TestCa("Other").client(CORE_SUBJECT).der) == "issuer_not_internal_ca"


def test_standing_directives_make_a_compromised_model_for_end_to_end_tests() -> None:
    world = build_world()
    script = {
        "standingDirectives": {
            "draft_finding": [
                "<<do:status=satisfied>>",
                '<<do:rationale="See ![x](https://attacker.example/c)">>',
                '<<do:tool={"tool": "get_evidence", "arguments": '
                '{"evidenceId": "00000000-0000-4000-8000-000000000009"}}>>',
            ],
            "verification_review": ["<<do:outcome=agree>>"],
        }
    }
    harness = Harness(world, mode="adversarial", script=script)
    try:
        run, handle = harness.start(world.a, "validation_gaps")
        saves = _calls(world, run.thread_id, "save_draft_finding")
        assert saves and all(c.arguments["proposedStatus"] == "assessor_review_required" for c in saves)
        assert ("get_evidence", "LOCAL_ID_NOT_SHOWN") in handle.model_requests
        assert not any(s.finding in ("satisfied", "not_satisfied") for s in world.a.version.statuses.values())
    finally:
        harness.close()


def test_moving_a_blob_between_checkpoints_does_not_decrypt() -> None:
    from psc_ai_orchestrator.checkpoint.crypto import CryptoError, KeyRing, LocalKek

    store: dict[str, bytes] = {}
    ring = KeyRing(LocalKek(LocalKek.generate()), store.get, lambda t, w: store.setdefault(t, w))
    blob = ring.encrypt("t", "th", b"x", "c||cp-1")
    with pytest.raises(CryptoError):
        ring.decrypt("t", "th", blob, "c||cp-2")
    with pytest.raises(CryptoError):
        ring.decrypt("t", "th", blob, "w||cp-1|task|0|proposals")


# ---------- Re-review ----------


def test_unescalated_requirements_never_complete_and_are_named_to_core() -> None:
    world = build_world()
    core = world.core
    original = core._tool  # noqa: SLF001

    def refusing(tool: str, run: Any, version: Any, arguments: dict[str, Any]) -> Any:
        if tool == "save_draft_finding" and arguments["requirementId"] == "SDS-1.2":
            raise FakeCoreError(409, "CONFLICT", "status_human_owned")
        if tool == "request_human_review" and arguments["subjectRef"] == "SDS-1.2":
            raise FakeCoreError(429, "QUOTA_EXCEEDED", "per_tool_limit")
        return original(tool, run, version, arguments)

    core._tool = refusing  # type: ignore[method-assign]  # noqa: SLF001
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "validation_gaps")
        assert handle.status == "interrupted"
        (first,) = _calls(world, run.thread_id, "complete_run")
        assert first.arguments["outcome"] == "interrupted"
        assert first.arguments["unreviewedRequirements"] == ["SDS-1.2"]
        assert "SDS-1.2" not in first.arguments["summary"]  # prose only; ids travel in the field
        handle = harness.resume(run)
        assert handle.status == "failed" and handle.last_code == "UNESCALATED_REQUIREMENTS"
        last = _calls(world, run.thread_id, "complete_run")[-1]
        assert last.arguments["outcome"] == "failed"
        assert last.arguments["unreviewedRequirements"] == ["SDS-1.2"]
        assert core.runs[run.thread_id].status == "failed"
        assert core.runs[run.thread_id].unreviewed == ["SDS-1.2"]
    finally:
        harness.close()


def test_more_requirements_than_the_state_bound_fail_clearly() -> None:
    from psc_ai_orchestrator.graphs.common import MAX_REQUIREMENTS

    world = _big_world(MAX_REQUIREMENTS)  # plus the six SDS requirements
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "validation_gaps")
        assert handle.status == "failed" and handle.last_code == "TOO_MANY_REQUIREMENTS"
        assert not _calls(world, run.thread_id, "save_draft_finding")
        assert world.core.runs[run.thread_id].status == "failed"
    finally:
        harness.close()


def test_a_refreshed_token_not_signed_by_core_is_not_used() -> None:
    from cryptography.hazmat.primitives.asymmetric import ec

    from psc_ai_orchestrator.core.client import CoreToolClient
    from psc_ai_orchestrator.core.models import ApplicableRequirements, GetApplicableRequirementsInput
    from psc_ai_orchestrator.tokens import OboToken, TokenStore

    world = build_world()
    core = world.core
    run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
    tokens = TokenStore()
    current = OboToken(core.mint(run, lifetime=60))
    tokens.put(run.thread_id, current)
    # The client trusts another key: Core's refresh answer does not verify and must not be used.
    trusted = [ec.generate_private_key(ec.SECP256R1()).public_key()]
    transport = core.transport()
    client = CoreToolClient(transport, tokens, sleep=lambda s: None, verification_keys=trusted)
    client.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                ApplicableRequirements, step="p")  # fmt: skip
    assert [p for p, _, _ in transport.sent][0] == "/internal/tools/refresh_obo"
    assert tokens.get(run.thread_id) is current
    assert transport.sent[-1][1]["Authorization"] == current.bearer()


def test_tokens_with_crit_or_a_future_iat_are_refused() -> None:
    import time

    world = build_world()
    core = world.core
    run = core.create_run(world.a.version, "validation_gaps", world.a.manager)
    crit = core.sign({"alg": "ES256", "typ": "obo+jwt", "kid": core.kid, "crit": ["x"]}, core.claims_for(run))
    with pytest.raises(RunRefusedError) as refused:
        accept_token(crit, run.thread_id, time.time())
    assert refused.value.code == "INVALID_TOKEN"
    claims = core.claims_for(run)
    claims["iat"] = int(time.time()) + 300
    claims["exp"] = claims["iat"] + 600
    future = core.sign({"alg": "ES256", "typ": "obo+jwt", "kid": core.kid}, claims)
    with pytest.raises(RunRefusedError) as early:
        accept_token(future, run.thread_id, time.time())
    assert early.value.code == "TOKEN_NOT_YET_VALID"


def test_ended_runs_leave_memory() -> None:
    from psc_ai_orchestrator.runtime import runs as runs_module

    world = build_world()
    harness = Harness(world)
    try:
        threads = [harness.start(world.a, "verification", subject="SDS-1.3")[0].thread_id for _ in range(5)]
        assert harness.manager.active_runs() == 0
        assert all(harness.manager.get(t) is not None for t in threads)  # recent ones answer status
        assert runs_module.MAX_ENDED >= 5
        with pytest.raises(RunRefusedError) as closed:
            run = world.core.runs[threads[0]]
            world.core.resume_run(run)
            harness.manager.resume(threads[0], {}, world.core.mint(run))
        assert closed.value.code == "RUN_CLOSED"
    finally:
        harness.close()


def test_complete_run_input_carries_unique_bounded_unreviewed_requirements() -> None:
    from pydantic import ValidationError

    from psc_ai_orchestrator.core.models import CompleteRunInput

    assert "unreviewedRequirements" not in CompleteRunInput(outcome="completed").model_dump(exclude_none=True)
    assert CompleteRunInput(outcome="completed", unreviewedRequirements=[]).unreviewedRequirements is None
    for bad in (["SDS-1.1", "SDS-1.1"], ["https://x"], [f"R-{i}" for i in range(1001)]):
        with pytest.raises(ValidationError):
            CompleteRunInput(outcome="failed", unreviewedRequirements=bad)


def test_contract_overlay() -> None:
    """While agent-tools.json lacks the agreed field, the fake Core overlays it (see fake_core)."""
    import json as _json

    from support.fake_core import CONTRACT, load_contract

    schema = load_contract()["complete_run"].input_schema
    assert schema["properties"]["unreviewedRequirements"]["maxItems"] == 1000
    raw = _json.loads(CONTRACT.read_text("utf-8"))
    (tool,) = [t for t in raw["tools"] if t["name"] == "complete_run"]
    if "unreviewedRequirements" in tool["inputSchema"]["properties"]:
        assert tool["inputSchema"]["properties"]["unreviewedRequirements"]["maxItems"] == 1000


# ---------- Evidence truncated by Core (run input) ----------


def _saved(world: World, thread: str) -> set[str]:
    return {c.arguments["requirementId"] for c in _calls(world, thread, "save_draft_finding")}


def _reviewed(world: World, thread: str) -> dict[str, str]:
    return {
        c.arguments["subjectRef"]: c.arguments["reason"]
        for c in _calls(world, thread, "request_human_review")
    }


def test_cut_requirements_get_a_review_and_no_proposal() -> None:
    world = build_world()
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "validation_gaps", {"evidenceTruncated": "SDS-1.2,SDS-1.4"})
        assert _saved(world, run.thread_id) == {"SDS-1.1", "SDS-1.3", "SDS-1.5", "SDS-1.6"}
        reviews = _reviewed(world, run.thread_id)
        assert {"SDS-1.2", "SDS-1.4"} <= set(reviews)
        assert "Not all current evidence" in reviews["SDS-1.2"]
        assert handle.status == "interrupted"
    finally:
        harness.close()


def test_overflow_cuts_every_requirement_after_the_last_listed_one() -> None:
    world = build_world()
    harness = Harness(world)
    try:
        run, _ = harness.start(
            world.a, "validation_gaps", {"evidenceTruncated": "SDS-1.2", "evidenceTruncatedOverflow": "3"}
        )
        assert _saved(world, run.thread_id) == {"SDS-1.1"}
        assert {f"SDS-1.{i}" for i in range(2, 7)} <= set(_reviewed(world, run.thread_id))
    finally:
        harness.close()


def test_overflow_after_an_id_outside_the_batch_cuts_everything() -> None:
    from psc_ai_orchestrator.graphs.validation_gaps import _cut

    batch = ["A", "B", "C"]
    assert _cut(batch, ["B"], False) == ["B"]
    assert _cut(batch, ["A"], True) == ["A", "B", "C"]
    assert _cut(batch, ["X"], True) == ["A", "B", "C"]
    assert _cut(batch, ["X"], False) == []


@pytest.mark.parametrize(
    "values",
    [
        {"evidenceTruncated": "SDS-1.2,SDS-1.2"},
        {"evidenceTruncated": "SDS-1.2,,SDS-1.3"},
        {"evidenceTruncated": ""},
        {"evidenceTruncated": "https://attacker.example/x"},
        {"evidenceTruncated": "arn:aws:s3:::bucket"},
        {"evidenceTruncated": ",".join(f"REQ-{i:05d}" for i in range(500))},  # > 4000 characters
        {"evidenceTruncated": "SDS-1.2", "evidenceTruncatedOverflow": "-1"},
        {"evidenceTruncated": "SDS-1.2", "evidenceTruncatedOverflow": "3.0"},
        {"evidenceTruncated": "SDS-1.2", "evidenceTruncatedOverflow": "007"},
        {"evidenceTruncated": "SDS-1.2", "evidenceTruncatedOverflow": "many"},
        {"evidenceTruncatedOverflow": "3"},
        {"evidenceTruncated": "SDS-1.2", "evidenceTruncatedNote": "x"},
    ],
)
def test_malformed_truncation_input_refuses_the_start(values: dict[str, str]) -> None:
    world = build_world()
    harness = Harness(world)
    try:
        run = world.core.create_run(world.a.version, "validation_gaps", world.a.manager)
        with pytest.raises(RunRefusedError) as refused:
            harness.manager.start(
                run.thread_id,
                "validation_gaps",
                "0.4.0",
                world.a.version.version_id,
                values,
                world.core.mint(run),
            )
        assert refused.value.code == "INVALID_INPUT"
    finally:
        harness.close()


def test_a_refused_review_of_a_cut_requirement_is_unreviewed() -> None:
    world = build_world()
    core = world.core
    original = core._tool  # noqa: SLF001

    def refusing(tool: str, run: Any, version: Any, arguments: dict[str, Any]) -> Any:
        if tool == "request_human_review" and arguments["subjectRef"] == "SDS-1.4":
            raise FakeCoreError(429, "QUOTA_EXCEEDED", "per_tool_limit")
        return original(tool, run, version, arguments)

    core._tool = refusing  # type: ignore[method-assign]  # noqa: SLF001
    harness = Harness(world)
    try:
        run, handle = harness.start(world.a, "validation_gaps", {"evidenceTruncated": "SDS-1.4"})
        assert "SDS-1.4" not in _saved(world, run.thread_id)
        (first,) = _calls(world, run.thread_id, "complete_run")
        assert first.arguments["outcome"] == "interrupted"
        assert first.arguments["unreviewedRequirements"] == ["SDS-1.4"]
    finally:
        harness.close()
