"""Core tool client: headers, idempotency, token refresh and loss, retries, limits, envelopes, mTLS."""

from __future__ import annotations

import copy
import json
import pickle
import uuid
from pathlib import Path

import pytest
from support.fake_core import RawResponse
from support.tls_core import tls_core
from support.world import build_world

from psc_ai_orchestrator.core.client import (
    CallLog,
    CoreProtocolError,
    CoreToolClient,
    CoreUnavailableError,
    TokenUnavailableError,
    ToolRefusedError,
    idempotency_key,
)
from psc_ai_orchestrator.core.models import (
    ApplicableRequirements,
    GetApplicableRequirementsInput,
    RequestHumanReviewInput,
    ReviewRequested,
)
from psc_ai_orchestrator.core.transport import HttpsTransport, TransportError, client_context
from psc_ai_orchestrator.tokens import OboToken, TokenError, TokenStore


def _setup(lifetime: int | None = None):  # type: ignore[no-untyped-def]
    world = build_world()
    run = world.core.create_run(world.a.version, "validation_gaps", world.a.manager)
    tokens = TokenStore()
    tokens.put(run.thread_id, OboToken(world.core.mint(run, lifetime=lifetime)))
    transport = world.core.transport()
    return world, run, tokens, transport, CoreToolClient(transport, tokens, sleep=lambda s: None)


def test_every_call_carries_token_thread_and_a_stable_step_key() -> None:
    world, run, tokens, transport, client = _setup()
    for _ in range(2):
        client.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                    ApplicableRequirements, step="plan|page|0")  # fmt: skip
    (_, first, _), (_, second, _) = transport.sent
    assert first["Authorization"].startswith("Bearer ")
    assert first["X-Run-Thread-Id"] == run.thread_id
    assert first["Idempotency-Key"] == second["Idempotency-Key"]
    assert str(uuid.UUID(first["Idempotency-Key"])) == first["Idempotency-Key"]
    assert first["Content-Length"] == str(len(transport.sent[0][2]))
    assert idempotency_key(run.thread_id, "a") != idempotency_key(run.thread_id, "b")
    assert idempotency_key(run.thread_id, "a") != idempotency_key(str(uuid.uuid4()), "a")


def test_a_retried_proposal_is_replayed_by_core_not_repeated() -> None:
    world, run, tokens, transport, client = _setup()
    args = RequestHumanReviewInput(subjectRef="SDS-1.3", reason="Synthetic review request.")
    one = client.call(run.thread_id, "request_human_review", args, ReviewRequested, step="s1")
    two = client.call(run.thread_id, "request_human_review", args, ReviewRequested, step="s1")
    assert one.data.reviewId == two.data.reviewId
    assert (
        sum(
            1
            for r in world.core.reviews
            if r.kind == "ai_review_request" and r.tenant_id == world.a.tenant_id
        )
        == 1
    )


def test_the_envelope_is_kept() -> None:
    world, run, tokens, transport, client = _setup()
    evidence_id = world.placeholders["ownEvidence"]
    from psc_ai_orchestrator.core.models import Evidence, GetEvidenceInput

    result = client.call(
        run.thread_id, "get_evidence", GetEvidenceInput(evidenceId=evidence_id), Evidence, step="e"
    )
    assert result.trust == "untrusted_tenant_content"


def test_tokens_are_refreshed_before_expiry_and_the_answer_is_not_kept() -> None:
    world, run, tokens, transport, client = _setup(lifetime=60)
    before = tokens.get(run.thread_id)
    client.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                ApplicableRequirements, step="p")  # fmt: skip
    after = tokens.get(run.thread_id)
    assert after is not None and after is not before
    assert [p for p, _, _ in transport.sent] == [
        "/internal/tools/refresh_obo",
        "/internal/tools/get_applicable_requirements",
    ]
    assert transport.sent[1][1]["Authorization"] == after.bearer()


def test_a_refused_token_is_dropped_and_the_run_waits_for_core() -> None:
    world, run, tokens, transport, client = _setup()
    world.a.manager.active = False
    with pytest.raises(ToolRefusedError) as refused:
        client.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                    ApplicableRequirements, step="p")  # fmt: skip
    assert refused.value.status == 401
    assert tokens.get(run.thread_id) is None
    with pytest.raises(TokenUnavailableError):
        client.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                    ApplicableRequirements, step="p")  # fmt: skip


class _Flaky:
    def __init__(self, answers: list[RawResponse | Exception]) -> None:
        self.answers = answers
        self.keys: list[str] = []

    def post(self, path: str, headers: dict[str, str], body: bytes) -> RawResponse:
        self.keys.append(headers["Idempotency-Key"])
        answer = self.answers.pop(0)
        if isinstance(answer, Exception):
            raise answer
        return answer


def test_unavailable_core_is_retried_with_the_same_key_then_given_up() -> None:
    world, run, tokens, _, _ = _setup()
    ok = RawResponse(
        200,
        "application/json",
        json.dumps({"trust": "platform", "data": {"items": [], "nextCursor": None}}).encode(),
    )
    flaky = _Flaky([TransportError("x"), RawResponse(503, "text/plain", b""), ok])
    client = CoreToolClient(flaky, tokens, sleep=lambda s: None)
    client.call(
        run.thread_id,
        "get_applicable_requirements",
        GetApplicableRequirementsInput(),
        ApplicableRequirements,
        step="p",
    )
    assert len(set(flaky.keys)) == 1 and len(flaky.keys) == 3
    down = CoreToolClient(_Flaky([TransportError("x")] * 3), tokens, sleep=lambda s: None)
    with pytest.raises(CoreUnavailableError):
        down.call(
            run.thread_id,
            "get_applicable_requirements",
            GetApplicableRequirementsInput(),
            ApplicableRequirements,
            step="p",
        )


def test_answers_outside_the_contract_are_refused() -> None:
    world, run, tokens, _, _ = _setup()
    for answer in (
        RawResponse(
            200, "application/json", b'{"trust":"platform","data":{"items":[],"nextCursor":null,"x":1}}'
        ),
        RawResponse(200, "application/json", b'{"trust":"trusted","data":{"items":[],"nextCursor":null}}'),
        RawResponse(200, "application/json", b'{"trust":"platform","trust":"platform","data":{}}'),
        RawResponse(403, "text/html", b"<html>proxy</html>"),
    ):
        client = CoreToolClient(_Flaky([answer]), tokens, sleep=lambda s: None)
        with pytest.raises(CoreProtocolError):
            client.call(
                run.thread_id,
                "get_applicable_requirements",
                GetApplicableRequirementsInput(),
                ApplicableRequirements,
                step="p",
            )


def test_local_refusals_before_anything_is_sent() -> None:
    world, run, tokens, transport, client = _setup()
    log = CallLog()
    assert client.call_raw(
        run.thread_id,
        "request_human_review",
        {"subjectRef": "SDS-1.3", "reason": "x" * 70_000},
        step="big",
        log=log,
    ) == (413, "PAYLOAD_TOO_LARGE")
    assert client.call_raw(run.thread_id, "refresh_obo", {}, step="r", log=log) == (400, "INVALID_TOOL_NAME")
    assert client.call_raw(run.thread_id, "../admin", {}, step="r", log=log) == (400, "INVALID_TOOL_NAME")
    assert transport.sent == []


def test_tokens_never_show_their_value_and_cannot_be_serialised() -> None:
    world, run, tokens, _, _ = _setup()
    token = tokens.get(run.thread_id)
    assert token is not None
    value = token.bearer()[7:]
    assert value not in repr(token) and value not in str(token) and value not in repr(tokens)
    with pytest.raises(TypeError):
        pickle.dumps(token)
    with pytest.raises(TypeError):
        copy.deepcopy(token)
    with pytest.raises(TokenError):
        tokens.put(str(uuid.uuid4()), token)  # a token is only ever kept under its own thread


def test_https_transport_uses_tls13_mutual_auth_and_content_length(tmp_path: Path) -> None:
    world, run, tokens, _, _ = _setup()
    with tls_core(world.core, world.ca, tmp_path) as (port, seen):
        cert, key = world.ai.write(tmp_path, "ai")
        context = client_context(tmp_path / "core-ca.pem", cert, key)
        client = CoreToolClient(HttpsTransport("localhost", port, context), tokens, sleep=lambda s: None)
        client.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                    ApplicableRequirements, step="p")  # fmt: skip
        assert seen[0]["tls"] == "TLSv1.3"
        assert "Content-Length" in seen[0] and "Transfer-Encoding" not in seen[0]
        # A certificate the token is not bound to is refused by Core (cnf.x5t#S256).
        other_cert, other_key = world.ai_other_key.write(tmp_path, "other")
        other = CoreToolClient(
            HttpsTransport(
                "localhost", port, client_context(tmp_path / "core-ca.pem", other_cert, other_key)
            ),
            tokens,
            sleep=lambda s: None,
        )
        with pytest.raises(ToolRefusedError) as refused:
            other.call(run.thread_id, "get_applicable_requirements", GetApplicableRequirementsInput(),
                       ApplicableRequirements, step="p2")  # fmt: skip
        assert refused.value.status == 401


def test_https_transport_refuses_a_server_outside_the_internal_ca(tmp_path: Path) -> None:
    from support.pki import TestCa

    world, run, tokens, _, _ = _setup()
    with tls_core(world.core, world.ca, tmp_path) as (port, _):
        rogue = TestCa("Rogue").write(tmp_path, "rogue-ca")
        cert, key = world.ai.write(tmp_path, "ai")
        transport = HttpsTransport("localhost", port, client_context(rogue, cert, key))
        with pytest.raises(TransportError):
            transport.post("/internal/tools/get_applicable_requirements", {}, b"{}")
