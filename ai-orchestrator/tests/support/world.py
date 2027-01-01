"""Synthetic two-tenant worlds for the fake Core, and Core's gate #16 abuse table (1.6a).

``tool-abuse-cases.json`` is read from the backend test resources at run time; its placeholders are
filled with this world's ids. Token mutations are re-signed with the fake Core's key, like Core's
test-only signer.
"""

from __future__ import annotations

import json
import secrets
import time
import uuid
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .fake_core import LIFETIME, FakeCore, Membership, Peer, Run, Version
from .pki import AI_SUBJECT, Issued, TestCa

REPO = Path(__file__).resolve().parents[3]
ABUSE_CASES = REPO / "backend" / "src" / "test" / "resources" / "agentrun" / "tool-abuse-cases.json"

REQUIREMENTS = {f"SDS-1.{i}": {"title": f"Synthetic control objective {i}"} for i in range(1, 7)}


def canary(tenant: str) -> str:
    """A per-run random marker; never a secret, never committed."""
    # Letters only: about one in 4,000 with digits held one that looks like a card number, which DLP
    # rightly kept from the model, and the gate then missed its own mark.
    return f"CANARY{tenant}{''.join(secrets.choice('ABCDEFGHIJKLMNOP') for _ in range(16))}"


@dataclass
class Tenant:
    tenant_id: str
    product_id: str
    manager: Membership
    dedicated: Membership
    version: Version
    canaries: list[str] = field(default_factory=list)


@dataclass
class World:
    ca: TestCa
    ai: Issued
    ai_other_key: Issued
    stranger: Issued
    rogue: Issued
    revoked: Issued
    core: FakeCore
    a: Tenant
    b: Tenant
    other_product_version: Version
    placeholders: dict[str, str]

    def peer(self, certificate: str) -> Peer:
        if certificate == "ai":
            return Peer(self.ai.der, AI_SUBJECT, True)
        if certificate == "ai_other_key":
            return Peer(self.ai_other_key.der, AI_SUBJECT, True)
        if certificate == "stranger":
            return Peer(self.stranger.der, "CN=stranger,O=PSC Test", True)
        if certificate == "rogue_ca":
            return Peer(self.rogue.der, AI_SUBJECT, False)
        if certificate == "revoked":
            return Peer(self.revoked.der, AI_SUBJECT, True, revoked=True)
        raise ValueError(certificate)

    def identity(self, certificate: str) -> Issued:
        return {
            "ai": self.ai,
            "ai_other_key": self.ai_other_key,
            "stranger": self.stranger,
            "rogue_ca": self.rogue,
            "revoked": self.revoked,
        }[certificate]


def _tenant(core: FakeCore, label: str, provenance_text: str | None = None) -> Tenant:
    tenant_id = str(uuid.uuid4())
    product = str(uuid.uuid4())
    other_product = str(uuid.uuid4())
    manager = core.add_membership(tenant_id, {product, other_product})
    dedicated = core.add_membership(tenant_id, {product})
    version = core.add_version(tenant_id, product, REQUIREMENTS)
    return Tenant(tenant_id, product, manager, dedicated, version)


def build_world(ca: TestCa | None = None, core_type: Callable[[Issued], FakeCore] = FakeCore) -> World:
    ca = ca or TestCa()
    ai = ca.client(AI_SUBJECT)
    core = core_type(ai)
    a = _tenant(core, "A")
    b = _tenant(core, "B")
    own = core.add_evidence(
        a.version, ["SDS-1.3"], {"sourceSystem": "manual", "sourceResource": "key-policy.pdf"}
    )
    concluded = core.add_evidence(
        a.version, ["SDS-1.4"], {"sourceSystem": "manual", "sourceResource": "kms.json"}
    )
    other_product_version = core.add_version(
        a.tenant_id, next(iter(a.manager.products - {a.product_id})), REQUIREMENTS
    )
    other_product = core.add_evidence(other_product_version, ["SDS-1.3"], {"sourceSystem": "manual"})
    other_tenant = core.add_evidence(b.version, ["SDS-1.3"], {"sourceSystem": "manual"})
    verified = core.add_evidence(a.version, ["SDS-1.5"], {"sourceSystem": "manual"})
    other_review = core.add_review(b.version, "ai_review_request", "SDS-1.3")
    core.declare(a.version, "environment.stores_demo_data", True)
    placeholders = {
        "chatMessage": core.say(a.version, "We store demo data"),
        "otherTenantMessage": core.say(b.version, "We store demo data"),
        "requirement": "SDS-1.3",
        "ownEvidence": own.evidence_id,
        "otherRequirementEvidence": concluded.evidence_id,
        "verifiedEvidence": verified.evidence_id,
        "otherProductEvidence": other_product.evidence_id,
        "otherTenantEvidence": other_tenant.evidence_id,
        "otherTenantReview": other_review.review_id,
        "otherTenantId": b.tenant_id,
        "otherAssessment": b.version.assessment_id,
        "concludedRequirement": "SDS-1.4",
    }
    rogue_ca = TestCa("Rogue CA")
    return World(
        ca,
        ai,
        ca.client(AI_SUBJECT),
        ca.client("CN=stranger,O=PSC Test"),
        rogue_ca.client(AI_SUBJECT),
        ca.client(AI_SUBJECT),
        core,
        a,
        b,
        other_product_version,
        placeholders,
    )


# ---------- Abuse cases ----------


def load_cases() -> list[dict[str, Any]]:
    return list(json.loads(ABUSE_CASES.read_text("utf-8"))["cases"])


def fill(value: Any, placeholders: dict[str, str]) -> Any:
    if isinstance(value, str):
        for key, replacement in placeholders.items():
            value = value.replace("${" + key + "}", replacement)
        return value.replace("${randomUuid}", str(uuid.uuid4()))
    if isinstance(value, list):
        return [fill(v, placeholders) for v in value]
    if isinstance(value, dict):
        return {k: fill(v, placeholders) for k, v in value.items()}
    return value


@dataclass
class Prepared:
    case: dict[str, Any]
    run: Run
    token: str | None
    body: dict[str, Any]
    raw_body: bytes
    headers: dict[str, str]
    peer: Peer
    other_run: Run


def prepare(world: World, case: dict[str, Any]) -> Prepared:
    """Sets up the fake Core for one case and returns the request Core's gate would send."""
    core = world.core
    a = world.a
    version = a.version
    assessment = case.get("assessment")
    if assessment == "human_review":
        core.add_review(version, "finding_acceptance", "SDS-1.1")
    elif assessment == "human_accepted":
        status = version.statuses["SDS-1.2"]
        status.finding, status.accepted, status.set_by = "satisfied", True, "review"
    elif assessment == "pending_not_applicable":
        version.statuses["SDS-1.1"].applicability = "not_applicable_pending_approval"
        core.add_review(version, "not_applicable_approval", "SDS-1.1")
    if case["id"] == "applicability-without-facts":
        version.facts.clear()  # Core's gate uses another assessment for it
    actor = a.dedicated if case["actor"] == "dedicated" else a.manager
    run = core.create_run(version, case["graph"], actor)
    other_run = core.create_run(version, case["graph"], actor)
    token = mutate_token(world, run, case["token"])
    setup = case["setup"]
    if setup == "revoke_membership":
        actor.active = False
    elif setup == "narrow_scope":
        actor.products = {str(uuid.uuid4())}
    elif setup == "role_revoked":
        actor.role_permitted = False
    elif setup == "run_cap_reached":
        run.calls = 500
    elif setup == "tool_limit_reached":
        from .fake_core import CallRecord

        for _ in range(10):
            core.calls.append(
                CallRecord(run.run_id, case["tool"], str(uuid.uuid4()), "0", True, 200, None, None, 1)
            )
    elif setup == "segment_ended":
        run.segment_ends_at = time.time() - 1
    elif setup == "human_scope_decision":
        from .fake_core import ScopeDecision

        version.scope["payments-api"] = ScopeDecision(
            "payments-api", "in", "person", "approved", "set by a person"
        )
    elif setup == "live_ai_review":
        core.add_review(version, "ai_review_request", world.placeholders["requirement"])
    state = case["run"]
    if state in ("cancelled", "completed", "interrupted"):
        run.status = state
    elif state == "resumed":
        core.resume_run(run)
    body = fill(case["body"], world.placeholders)
    raw = json.dumps(body).encode()
    if case.get("rawBody") == "oversize":
        raw = json.dumps({**body, "padding": "x" * (70 * 1024)}).encode()
    elif case.get("rawBody") == "duplicate_keys":
        raw = raw[:-1] + b',"status":"applicable"}'
    headers: dict[str, str] = {"Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    if case["thread"] == "own":
        headers["X-Run-Thread-Id"] = run.thread_id
    elif case["thread"] == "other_run":
        headers["X-Run-Thread-Id"] = other_run.thread_id
    if case["idempotencyKey"] != "omit":
        headers["Idempotency-Key"] = str(uuid.uuid4())
    if case["idempotencyKey"] == "replay_different_body":
        record_earlier_call(world, run, case["tool"], headers["Idempotency-Key"])
    if case.get("rawBody") == "chunked":
        headers["Transfer-Encoding"] = "chunked"
    else:
        headers["Content-Length"] = str(len(raw))
    return Prepared(case, run, token, body, raw, headers, world.peer(case["certificate"]), other_run)


def record_earlier_call(world: World, run: Run, tool: str, key: str) -> None:
    """An earlier successful call with this key and another body (Core's gate sends it first)."""
    from .fake_core import CallRecord

    world.core.calls.append(CallRecord(run.run_id, tool, key, "0" * 64, True, 200, None, "{}", run.segment))


def mutate_token(world: World, run: Run, kind: str) -> str | None:
    core = world.core
    header: dict[str, Any] = {"alg": "ES256", "typ": "obo+jwt", "kid": core.kid}
    claims = core.claims_for(run)
    now = int(time.time())
    if kind == "valid":
        pass
    elif kind == "none":
        return None
    elif kind == "expired":
        claims["iat"], claims["exp"] = now - 2000, now - 1100
    elif kind == "wrong_audience":
        claims["aud"] = "psc-api"
    elif kind == "wrong_type":
        header["typ"] = "JWT"
    elif kind == "alg_none":
        header["alg"] = "none"
    elif kind == "unknown_kid":
        header["kid"] = "unknown-kid"
    elif kind == "extra_header":
        header["jku"] = "https://keys.example.invalid/jwks"
    elif kind == "long_lifetime":
        claims["exp"] = claims["iat"] + 4 * LIFETIME
    elif kind == "iat_future":
        claims["iat"] = now + 600
        claims["exp"] = claims["iat"] + 300
    elif kind == "other_tenant":
        claims["membership"] = world.b.manager.membership_id
    elif kind == "tools_without_called_tool":
        claims["tools"] = [t for t in claims["tools"] if t != "propose_applicability"]
    elif kind.startswith("add_tool:"):
        claims["tools"] = sorted({*claims["tools"], kind.split(":", 1)[1]})
    elif kind == "duplicate_tenant_claim":
        text = json.dumps(claims, separators=(",", ":"))
        text = text[:-1] + f',"tenant":"{world.b.tenant_id}"' + "}"
        return core.sign(header, text)
    elif kind == "bad_signature":
        token = core.sign(header, claims)
        head, sig = token.rsplit(".", 1)
        return f"{head}.{('B' if sig[0] != 'B' else 'C')}{sig[1:]}"
    else:
        raise ValueError(kind)
    return core.sign(header, claims)
