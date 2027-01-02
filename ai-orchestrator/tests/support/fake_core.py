"""A fake Core tool listener that mirrors Core's refusals (1.6a: ToolListener, OboValidator,
ToolDispatcher, Tools, TextChecks, the G9/G13 vocabulary, AiProposals and G16).

It is a test double for the AI service's gates, not a second implementation of Core: business rules
that are not about refusing a call are reduced to what the gates observe. Its fidelity is checked by
replaying Core's own gate #16 table (``tool-abuse-cases.json``) against it (``test_fake_core_fidelity``).
The contract (tools, permissions, implemented set, input schemas) is read from ``agent-tools.json``;
the vocabulary from Core's ``vocabulary-v1.json``. All data is synthetic.
"""

from __future__ import annotations

import base64
import copy
import hashlib
import json
import re
import threading
import time
import uuid
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature
from psc_dlp import scan_text

from psc_ai_orchestrator.core.transport import RawResponse, TransportError
from psc_ai_orchestrator.guard.text import LINK, MARKUP

from .pki import AI_SUBJECT, Issued

REPO = Path(__file__).resolve().parents[3]
CONTRACT = REPO / "documentation" / "architecture" / "api" / "agent-tools.json"
VOCABULARY = REPO / "backend" / "src" / "main" / "resources" / "guardrails" / "vocabulary-v1.json"

ISSUER = "psc-core"
AUDIENCE = "psc-internal-tools"
LIFETIME = 900
SKEW = 30
MAX_CALLS = 500
KEPT_CALLS = 10  # for the end of the run
MAX_BODY = 64 * 1024
MAX_RESPONSE = 64 * 1024
SEGMENT_SECONDS = 1800

GRAPH_SCOPES: dict[str, frozenset[str]] = {
    "discovery": frozenset(
        {
            "assessment:read",
            "architecture:read",
            "architecture:propose",
            "evidence:search",
            "evidence:read",
            "catalogue:read",
            "facts:read",
            "chat:read",
            "chat:post",
        }
    ),
    "scoping_applicability": frozenset(
        {
            "assessment:read",
            "architecture:read",
            "catalogue:read",
            "knowledge:search",
            "evidence:search",
            "rules:evaluate",
            "scope:propose",
            "applicability:propose",
            "facts:read",
            "chat:post",
        }
    ),
    "planning_collection": frozenset(
        {
            "assessment:read",
            "catalogue:read",
            "evidence:plan",
            "evidence:collect",
            "evidence:draft",
            "testing:read",
            "testing:plan",
        }
    ),
    "validation_gaps": frozenset(
        {
            "catalogue:read",
            "assessment:read",
            "evidence:read",
            "evidence:search",
            "knowledge:search",
            "rules:evaluate",
            "testing:read",
            "finding:propose",
            "review:request",
        }
    ),
    "verification": frozenset(
        {"catalogue:read", "assessment:read", "evidence:read", "rules:evaluate", "verification:propose"}
    ),
    "reporting": frozenset({"assessment:read", "report:generate"}),
}
NEVER_PERMISSIONS = frozenset({"core-only", "human-or-core-only"})
CONCLUSIVE = frozenset({"satisfied", "not_satisfied", "not_applicable"})
UNTRUSTED = "untrusted_tenant_content"
PLATFORM = "platform"


def b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def unb64(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def _in_words(text: str, wanted: str) -> bool:
    """Whether the words stand in the text, not as a part of longer words."""
    if not wanted:
        return False
    start, end = (r"(?<![^\W_])" * wanted[:1].isalnum(), r"(?![^\W_])" * wanted[-1:].isalnum())
    return re.search(start + re.escape(wanted) + end, " ".join(text.split())) is not None


class _DupError(ValueError):
    pass


def strict_json(raw: bytes) -> Any:
    def pairs(items: list[tuple[str, Any]]) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for k, v in items:
            if k in out:
                raise _DupError
            out[k] = v
        return out

    return json.loads(raw.decode("utf-8"), object_pairs_hook=pairs)


# ---------- The contract ----------


@dataclass(frozen=True)
class ToolDef:
    name: str
    permissions: tuple[str, ...]
    implemented: bool
    ai_callable: bool
    per_run_limit: int | None
    input_schema: dict[str, Any]
    state_changing: bool


# Agreed 1.6b contract change (complete_run.unreviewedRequirements), applied here until Core's
# agent-tools.json carries it; test_contract_overlay notices when it does and the overlay can go.
UNREVIEWED = {
    "type": "array",
    "maxItems": 1000,
    "uniqueItems": True,
    "items": {"type": "string", "pattern": "^(?![Aa][Rr][Nn]:)[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$"},
}


def load_contract() -> dict[str, ToolDef]:
    doc = json.loads(CONTRACT.read_text("utf-8"))
    for tool in doc["tools"]:
        if tool["name"] == "complete_run":
            tool["inputSchema"]["properties"].setdefault("unreviewedRequirements", UNREVIEWED)
    return {
        t["name"]: ToolDef(
            t["name"],
            tuple(t["permissions"]),
            t.get("availability") == "implemented",
            bool(t.get("aiCallable")),
            t.get("perRunLimit"),
            t.get("inputSchema", {}),
            t.get("category") in ("propose", "side_effect"),
        )
        for t in doc["tools"]
    }


_UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.I)


def validate(schema: Mapping[str, Any], value: Any, path: str = "") -> list[str]:
    """The subset of JSON Schema the tool contract uses."""
    problems: list[str] = []
    if "enum" in schema and value not in schema["enum"]:
        return [f"{path}: enum"]
    kind = schema.get("type")
    kinds = kind if isinstance(kind, list) else [kind] if kind else []
    if kinds:
        ok = any(
            (k == "object" and isinstance(value, dict))
            or (k == "array" and isinstance(value, list))
            or (k == "string" and isinstance(value, str))
            or (k == "integer" and isinstance(value, int) and not isinstance(value, bool))
            or (k == "boolean" and isinstance(value, bool))
            or (k == "null" and value is None)
            for k in kinds
        )
        if not ok:
            return [f"{path}: type"]
    if isinstance(value, dict):
        props = schema.get("properties", {})
        for name in schema.get("required", []):
            if name not in value:
                problems.append(f"{path}.{name}: required")
        if schema.get("additionalProperties") is False:
            problems += [f"{path}.{k}: additionalProperties" for k in value if k not in props]
        for name, sub in props.items():
            if name in value:
                problems += validate(sub, value[name], f"{path}.{name}")
    if isinstance(value, list):
        if "maxItems" in schema and len(value) > schema["maxItems"]:
            problems.append(f"{path}: maxItems")
        if schema.get("uniqueItems") and len({json.dumps(v, sort_keys=True) for v in value}) != len(value):
            problems.append(f"{path}: uniqueItems")
        if "items" in schema:
            for i, item in enumerate(value):
                problems += validate(schema["items"], item, f"{path}[{i}]")
    if isinstance(value, str):
        if "minLength" in schema and len(value) < schema["minLength"]:
            problems.append(f"{path}: minLength")
        if "maxLength" in schema and len(value) > schema["maxLength"]:
            problems.append(f"{path}: maxLength")
        if "pattern" in schema and not re.search(schema["pattern"], value):
            problems.append(f"{path}: pattern")
        if schema.get("format") == "uuid" and not _UUID.fullmatch(value):
            problems.append(f"{path}: format")
    if isinstance(value, int) and not isinstance(value, bool):
        if "minimum" in schema and value < schema["minimum"]:
            problems.append(f"{path}: minimum")
        if "maximum" in schema and value > schema["maximum"]:
            problems.append(f"{path}: maximum")
    return problems


# ---------- World ----------


@dataclass
class Membership:
    membership_id: str
    tenant_id: str
    user_id: str
    products: set[str]
    active: bool = True
    role_permitted: bool = True


@dataclass
class Status:
    applicability: str = "applicable"
    evidence_validation: str = "pending"
    finding: str = "not_assessed"
    proposed_finding: str | None = None
    approval: str = "none"
    critical: bool = False
    set_by: str | None = None  # ai | person | review
    accepted: bool = False


# What synthetic evidence says unless a test says otherwise.
TEXT = "The yearly key review was performed.\nDate of the review: 2026-11-02\n"
MAX_PAGE_BYTES = 60 * 1024


def readable_id() -> str:
    """A new id that DLP leaves alone. About 1 in 750 holds digits that look like a card number. Models get
    short names instead, but attacks written into evidence carry ids too, and must arrive whole."""
    while True:
        new = str(uuid.uuid4())
        if scan_text(new).outcome == "clean":
            return new


@dataclass
class EvidenceRecord:
    evidence_id: str
    tenant_id: str
    assessment_id: str
    product_id: str
    version_no: int
    requirement_ids: list[str]
    provenance: dict[str, Any]
    pack_id: str
    trust_level: str = "T2"
    pages: list[str] = field(default_factory=lambda: [TEXT])  # empty: its text cannot be shown
    created_at: str = "2026-12-01T00:00:00Z"


@dataclass
class Review:
    review_id: str
    tenant_id: str
    version_id: str
    kind: str
    subject_ref: str
    live: bool = True
    untrusted_reason: str = ""


@dataclass
class ScopeDecision:
    component_ref: str
    decision: str
    by: str
    approval_state: str
    justification: str


@dataclass
class Message:
    message_id: str
    role: str
    text: str
    fact: str | None = None
    component: str | None = None


# What the synthetic pack asks (fact, type, words).
QUESTIONS = [
    ("environment.stores_demo_data", "boolean", "Does this environment store demo data?"),
    ("environment.sites", "integer", "How many sites does this environment have?"),
    ("component.stores_demo_data", "boolean", "Does this component store demo data?"),
]
COMPONENTS_QUESTION = "Which systems belong to this environment?"


@dataclass
class CustomerFact:
    fact: str
    component: str | None
    value: bool | int | None
    label: str  # Core's: customer_declaration | ai_inference | unknown
    ref: str | None = None
    quote: str | None = None


@dataclass
class Version:
    version_id: str
    tenant_id: str
    assessment_id: str
    product_id: str
    pack_id: str
    pack_version: str
    current: bool = True
    lifecycle_state: str = "validation"
    statuses: dict[str, Status] = field(default_factory=dict)
    catalogue: dict[str, dict[str, Any]] = field(default_factory=dict)
    rules: dict[str, list[dict[str, Any]]] = field(default_factory=dict)
    scope: dict[str, ScopeDecision] = field(default_factory=dict)
    messages: list[Message] = field(default_factory=list)
    facts: list[CustomerFact] = field(default_factory=list)
    guidance: list[dict[str, Any]] = field(default_factory=list)
    systems: list[dict[str, str]] = field(default_factory=list)  # name and type, confirmed by a person
    gap_title: str = "-"  # of every gap in the basis of a report
    architecture: dict[str, Any] | None = None  # proposed by the AI, waits for a person


@dataclass
class Run:
    run_id: str
    thread_id: str
    tenant_id: str
    version_id: str
    graph: str
    user_id: str
    membership_id: str
    product_id: str
    status: str = "running"
    segment: int = 1
    segment_ends_at: float = 0.0
    calls: int = 0
    subject_requirement_id: str | None = None
    unreviewed: list[str] = field(default_factory=list)
    stopped_by: str | None = None


@dataclass
class CallRecord:
    run_id: str
    tool: str
    key: str | None
    sha256: str
    success: bool
    status: int
    code: str | None
    response: str | None
    segment: int
    arguments: Any = None


@dataclass
class Peer:
    der: bytes | None
    subject: str
    trusted: bool  # issued by the internal CA (a rogue CA fails the handshake)
    direct: bool = True
    revoked: bool = False  # on the internal CA's CRL (Core 1.7 L4)


class FakeCoreError(Exception):
    def __init__(
        self,
        status: int,
        code: str,
        reason: str,
        violations: list[dict[str, str]] | None = None,
        stored: str | None = None,
    ):
        super().__init__(code)
        self.status = status
        self.code = code
        self.reason = reason
        self.violations = violations or []
        self.stored = stored  # Core's storedResult on IDEMPOTENCY_KEY_REUSED (JSON text)


def _words(text: str) -> set[str]:
    return set(re.findall(r"[a-z0-9]{3,}", text.lower()))


def _best(hits: list[tuple[int, dict[str, Any]]], k: int) -> list[dict[str, Any]]:
    """Like Core's search, roughly: the most common words first; nothing without one."""
    return [h for score, h in sorted(hits, key=lambda x: -x[0]) if score > 0][:k]


def _rejected(code: str, message: str) -> FakeCoreError:
    return FakeCoreError(
        422, "GUARDRAIL_REJECTED", "guardrail_rejected", [{"code": code, "message": message}]
    )


def _not_from_rules() -> FakeCoreError:
    return FakeCoreError(
        422,
        "GUARDRAIL_REJECTED",
        "ai_result_not_from_rules",
        [{"code": "AI_RESULT_NOT_FROM_RULES", "message": "not what the rules say"}],
    )


class FakeCore:
    """Thread-safe; one instance per test world."""

    def __init__(self, ai_identity: Issued, *, clock: Callable[[], float] = time.time) -> None:
        self.ai_identity = ai_identity
        self.clock = clock
        self.contract = load_contract()
        vocab = json.loads(VOCABULARY.read_text("utf-8"))
        self.restricted = [
            re.compile(p.replace(r"[\p{L}\p{N}]", r"[^\W_]"), re.I) for p in vocab["restrictedPatterns"]
        ]
        self.scope_reduction = [t.lower() for t in vocab["scopeReductionTerms"]]
        self.independent_basis = [t.lower() for t in vocab["independentScopeBasisTerms"]]
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.kid = "obo-test-1"
        self.lock = threading.RLock()
        self.memberships: dict[str, Membership] = {}
        self.versions: dict[str, Version] = {}
        self.evidence: dict[str, EvidenceRecord] = {}
        self.reviews: list[Review] = []
        self.runs: dict[str, Run] = {}
        self.calls: list[CallRecord] = []
        self.verifications: list[dict[str, Any]] = []
        self.suggestions: list[dict[str, Any]] = []
        self.model_calls: list[dict[str, Any]] = []
        self.audit: list[dict[str, str]] = []
        self.applicability_rationale = "Rule evaluated over confirmed facts"
        self.stored_texts: list[str] = []  # every AI text Core accepted (rationale, reasons...)
        self.issued_tokens: list[str] = []
        self.on_call: Callable[[str, Any], None] | None = None

    # ---------- Building the world ----------

    def add_membership(self, tenant_id: str, products: set[str]) -> Membership:
        m = Membership(str(uuid.uuid4()), tenant_id, str(uuid.uuid4()), set(products))
        self.memberships[m.membership_id] = m
        return m

    def add_version(
        self,
        tenant_id: str,
        product_id: str,
        requirements: Mapping[str, Mapping[str, Any]],
        pack_id: str = "sds-demo",
    ) -> Version:
        v = Version(str(uuid.uuid4()), tenant_id, str(uuid.uuid4()), product_id, pack_id, "1.0.0")
        for rid, spec in requirements.items():
            v.statuses[rid] = Status(applicability=spec.get("applicability", "applicable"))
            v.catalogue[rid] = {
                "shortTitle": spec.get("title", f"Synthetic requirement {rid}"),
                "critical": bool(spec.get("critical", False)),
                "text": spec.get("text", f"The synthetic control {rid} is in place and reviewed."),
                "evidenceDefinitions": spec.get(
                    "definitions",
                    [
                        {
                            "definitionId": f"{rid}-EV",
                            "title": "Review record",
                            "validityDays": 365,
                            "questions": [
                                {"fact": "performed", "type": "boolean", "text": "Was the review performed?"}
                            ],
                        }
                    ],
                ),
            }
            v.guidance.append(
                {
                    "ref": f"DEMO-GUIDE:{rid}",
                    "documentTitle": "Demo guide",
                    "documentVersion": "1.0.0",
                    "heading": f"About {rid}",
                    "text": f"Synthetic guidance: a review record usually shows that {rid} is met.",
                    "requirementIds": [rid],
                }
            )
            v.rules[rid] = [
                {
                    "ruleId": f"{rid}-R1",
                    "ruleVersion": "1.0.0",
                    "ruleType": "evidence_presence",
                    "result": spec.get("rule", "true"),
                    **({"rationale": spec["ruleRationale"]} if "ruleRationale" in spec else {}),
                }
            ]
        self.versions[v.version_id] = v
        return v

    def add_evidence(
        self,
        version: Version,
        requirement_ids: list[str],
        provenance: dict[str, Any],
        product_id: str | None = None,
        pages: list[str] | None = None,
        evidence_id: str | None = None,
    ) -> EvidenceRecord:
        e = EvidenceRecord(
            evidence_id or readable_id(),
            version.tenant_id,
            version.assessment_id,
            product_id or version.product_id,
            1,
            list(requirement_ids),
            provenance,
            version.pack_id,
        )
        if pages is not None:
            e.pages = pages
        self.evidence[e.evidence_id] = e
        return e

    def add_review(self, version: Version, kind: str, subject: str) -> Review:
        r = Review(str(uuid.uuid4()), version.tenant_id, version.version_id, kind, subject)
        self.reviews.append(r)
        return r

    def create_run(
        self, version: Version, graph: str, membership: Membership, subject: str | None = None
    ) -> Run:
        run = Run(
            str(uuid.uuid4()),
            str(uuid.uuid4()),
            version.tenant_id,
            version.version_id,
            graph,
            membership.user_id,
            membership.membership_id,
            version.product_id,
            segment_ends_at=self.clock() + SEGMENT_SECONDS,
            subject_requirement_id=subject,
        )
        self.runs[run.thread_id] = run
        return run

    def tools_for(self, graph: str) -> list[str]:
        scopes = GRAPH_SCOPES[graph]
        return sorted(
            t.name
            for t in self.contract.values()
            if t.ai_callable
            and not set(t.permissions) & NEVER_PERMISSIONS
            and all(p == "run:complete" or p in scopes for p in t.permissions)
        )

    def resume_run(self, run: Run) -> None:
        run.segment += 1
        run.status = "running"
        run.segment_ends_at = self.clock() + SEGMENT_SECONDS

    # ---------- Tokens ----------

    def sign(
        self,
        header: dict[str, Any] | str,
        claims: dict[str, Any] | str,
        signer: ec.EllipticCurvePrivateKey | None = None,
    ) -> str:
        h = header if isinstance(header, str) else json.dumps(header, separators=(",", ":"))
        c = claims if isinstance(claims, str) else json.dumps(claims, separators=(",", ":"))
        signing_input = f"{b64(h.encode())}.{b64(c.encode())}"
        r, s = decode_dss_signature(
            (signer or self.key).sign(signing_input.encode("ascii"), ec.ECDSA(hashes.SHA256()))
        )
        signature = r.to_bytes(32) + s.to_bytes(32)
        token = f"{signing_input}.{b64(signature)}"
        self.issued_tokens.append(token)
        return token

    def claims_for(
        self, run: Run, *, tools: list[str] | None = None, now: float | None = None
    ) -> dict[str, Any]:
        m = self.memberships[run.membership_id]
        iat = int(now if now is not None else self.clock())
        return {
            "iss": ISSUER,
            "aud": AUDIENCE,
            "sub": run.user_id,
            "tenant": run.tenant_id,
            "membership": m.membership_id,
            "scope": [run.product_id],
            "assessmentVersionId": run.version_id,
            "threadId": run.thread_id,
            "seg": run.segment,
            "graph": run.graph,
            "tools": tools if tools is not None else self.tools_for(run.graph),
            "iat": iat,
            "exp": min(iat + LIFETIME, int(run.segment_ends_at)),
            "jti": str(uuid.uuid4()),
            "cnf": {"x5t#S256": self.ai_identity.thumbprint},
        }

    def mint(self, run: Run, *, lifetime: int | None = None, tools: list[str] | None = None) -> str:
        claims = self.claims_for(run, tools=tools)
        if lifetime is not None:
            claims["exp"] = claims["iat"] + lifetime
        return self.sign({"alg": "ES256", "typ": "obo+jwt", "kid": self.kid}, claims)

    def _verify_token(self, token: str | None) -> tuple[dict[str, Any] | None, str]:
        if token is None:
            return None, "no_token"
        if len(token) > 8192 or not re.fullmatch(
            r"[A-Za-z0-9_-]{2,1024}\.[A-Za-z0-9_-]{2,6000}\.[A-Za-z0-9_-]{86}", token
        ):
            return None, "token_malformed"
        h64, c64, s64 = token.split(".")
        try:
            header = strict_json(unb64(h64))
            claims = strict_json(unb64(c64))
            signature = unb64(s64)
        except (ValueError, _DupError):
            return None, "token_malformed"
        if not isinstance(header, dict) or set(header) != {"alg", "typ", "kid"}:
            return None, "token_bad_header"
        if header.get("alg") != "ES256":
            return None, "token_bad_algorithm"
        if header.get("typ") != "obo+jwt":
            return None, "token_wrong_type"
        if header.get("kid") != self.kid:
            return None, "token_unknown_key"
        try:
            der = encode_dss_signature(int.from_bytes(signature[:32]), int.from_bytes(signature[32:]))
            self.key.public_key().verify(der, f"{h64}.{c64}".encode("ascii"), ec.ECDSA(hashes.SHA256()))
        except Exception:  # noqa: BLE001
            return None, "token_bad_signature"
        expected = {
            "iss", "aud", "sub", "tenant", "membership", "scope", "assessmentVersionId",
            "threadId", "seg", "graph", "tools", "iat", "exp", "jti", "cnf",
        }  # fmt: skip
        if not isinstance(claims, dict) or set(claims) != expected:
            return None, "token_bad_claims"
        if claims["iss"] != ISSUER:
            return None, "token_wrong_issuer"
        if claims["aud"] != AUDIENCE:
            return None, "token_wrong_audience"
        iat, exp = claims["iat"], claims["exp"]
        if not (isinstance(iat, int) and isinstance(exp, int)) or exp <= iat or exp - iat > LIFETIME:
            return None, "token_bad_lifetime"
        now = self.clock()
        if not exp + SKEW > now:
            return None, "token_expired"
        if iat - SKEW > now:
            return None, "token_not_yet_valid"
        tools = claims["tools"]
        if not isinstance(tools, list) or any(
            t in ("submit_security_test", "cancel_security_test") for t in tools
        ):
            return None, "token_bad_claims"
        return claims, "ok"

    # ---------- Transport ----------

    def transport(
        self,
        identity: Issued | None = None,
        *,
        trusted: bool = True,
        subject: str | None = None,
        revoked: bool = False,
    ) -> FakeTransport:
        who = identity or self.ai_identity
        return FakeTransport(self, Peer(who.der, subject or AI_SUBJECT, trusted, revoked=revoked))

    def handle(self, path: str, headers: Mapping[str, str], body: bytes | None, peer: Peer) -> RawResponse:
        lowered = {k.lower(): v for k, v in headers.items()}
        try:
            with self.lock:
                return self._handle(path, lowered, body, peer)
        except FakeCoreError as e:
            problem: dict[str, Any] = {
                "type": "about:blank",
                "status": e.status,
                "code": e.code,
                "violations": e.violations,
            }
            if e.stored is not None:
                problem["storedResult"] = json.loads(e.stored)
            return RawResponse(e.status, "application/problem+json", json.dumps(problem).encode())

    def _platform_refusal(self, status: int, code: str, reason: str) -> FakeCoreError:
        self.audit.append({"action": "agentToolAuthentication", "reason": reason})
        return FakeCoreError(status, code, reason)

    def _handle(self, path: str, headers: Mapping[str, str], body: bytes | None, peer: Peer) -> RawResponse:
        if not peer.trusted:
            self.audit.append({"action": "agentToolAuthentication", "reason": "untrusted_client_certificate"})
            raise TransportError("handshake refused")
        if not path.startswith("/internal/tools/"):
            raise FakeCoreError(404, "NOT_FOUND", "not_found")
        # Core checks the leaf (issuer, usage, revocation) before the subject (1.7 L4).
        if peer.revoked:
            raise self._platform_refusal(401, "UNAUTHENTICATED", "certificate_revoked")
        if peer.subject != AI_SUBJECT:
            raise self._platform_refusal(401, "UNAUTHENTICATED", "unknown_subject")
        if headers.get("transfer-encoding", "").lower() == "chunked" or "content-length" not in headers:
            raise self._platform_refusal(411, "LENGTH_REQUIRED", "length_required")
        if body is not None and len(body) > MAX_BODY:
            raise self._platform_refusal(413, "PAYLOAD_TOO_LARGE", "payload_too_large")
        auth = headers.get("authorization")
        token = auth[7:] if auth and auth.startswith("Bearer ") else None
        claims, reason = self._verify_token(token)
        if claims is None:
            raise self._platform_refusal(401, "UNAUTHENTICATED", reason)
        thumb = b64(hashlib.sha256(peer.der or b"").digest())
        if claims["cnf"].get("x5t#S256") != thumb:
            raise self._platform_refusal(401, "UNAUTHENTICATED", "certificate_binding_mismatch")
        if headers.get("x-run-thread-id") != claims["threadId"]:
            raise self._platform_refusal(401, "UNAUTHENTICATED", "thread_mismatch")
        m = self.memberships.get(claims["membership"])
        if (
            m is None
            or m.tenant_id != claims["tenant"]
            or m.user_id != claims["sub"]
            or not m.active
            or not set(claims["scope"]) <= m.products
        ):
            raise self._platform_refusal(401, "UNAUTHENTICATED", "membership_not_active")
        if not m.role_permitted:
            raise self._platform_refusal(401, "UNAUTHENTICATED", "role_not_permitted")
        tool = path[len("/internal/tools/") :]
        tool = tool if re.fullmatch(r"[a-z][a-z0-9_]{0,63}", tool) else "invalid"
        return self._dispatch(tool, claims, headers.get("idempotency-key"), body or b"")

    # ---------- Dispatcher ----------

    def _dispatch(
        self, tool: str, claims: dict[str, Any], key_header: str | None, body: bytes
    ) -> RawResponse:
        sha = hashlib.sha256(body).hexdigest()
        run = self.runs.get(claims["threadId"])
        try:
            if run is None or run.tenant_id != claims["tenant"]:
                raise FakeCoreError(403, "FORBIDDEN", "run_not_found")
            if (
                run.version_id != claims["assessmentVersionId"]
                or run.graph != claims["graph"]
                or run.user_id != claims["sub"]
                or run.membership_id != claims["membership"]
                or set(claims["scope"]) != {run.product_id}
            ):
                raise FakeCoreError(403, "FORBIDDEN", "token_not_for_run")
            if run.status != "running" and tool != "record_ai_call":  # Core: for five minutes
                raise FakeCoreError(403, "RUN_NOT_ACTIVE", "run_not_running")
            if claims["seg"] != run.segment:
                raise FakeCoreError(403, "RUN_NOT_ACTIVE", "token_from_earlier_segment")
            if not set(claims["tools"]) <= set(self.tools_for(run.graph)):
                raise FakeCoreError(403, "FORBIDDEN", "token_tools_exceed_graph")
            if run.segment_ends_at <= self.clock():
                raise FakeCoreError(403, "RUN_NOT_ACTIVE", "run_segment_ended")
            reports = sum(1 for c in self.calls if c.run_id == run.run_id and c.tool == "record_ai_call")
            kept = 0 if tool in ("record_ai_call", "complete_run", "refresh_obo") else KEPT_CALLS
            if (reports if tool == "record_ai_call" else run.calls) >= MAX_CALLS - kept:
                raise FakeCoreError(429, "QUOTA_EXCEEDED", "run_call_cap")
            run.calls += tool != "record_ai_call"
        except FakeCoreError as e:
            self.audit.append(
                {"action": "agentToolCall", "outcome": "denied", "reason": e.reason, "tool": tool}
            )
            raise
        key = (
            key_header
            if key_header and _UUID.fullmatch(key_header) and key_header == key_header.lower()
            else None
        )
        try:
            return self._serve(run, tool, claims, key, body, sha)
        except FakeCoreError as e:
            self.calls.append(
                CallRecord(run.run_id, tool, key, sha, False, e.status, e.code, None, run.segment)
            )
            self.audit.append(
                {"action": "agentToolCall", "outcome": "denied", "reason": e.reason, "tool": tool}
            )
            raise

    def _parse(self, body: bytes) -> dict[str, Any]:
        if not body:
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
        try:
            value = strict_json(body)
        except (ValueError, _DupError):
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input") from None
        if not isinstance(value, dict):
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
        return value

    def _serve(
        self, run: Run, tool: str, claims: dict[str, Any], key: str | None, body: bytes, sha: str
    ) -> RawResponse:
        if key is None:
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
        if tool == "refresh_obo":
            return self._refresh(run, claims, key, body, sha)
        if tool == "record_ai_call":
            return self._record_call(run, key, body, sha)
        definition = self.contract.get(tool)
        if definition is None:
            raise FakeCoreError(404, "NOT_FOUND", "not_found")
        if tool not in claims["tools"]:
            raise FakeCoreError(403, "FORBIDDEN", "tool_not_in_token")
        scopes = GRAPH_SCOPES[run.graph]
        if not all(p == "run:complete" or p in scopes for p in definition.permissions):
            raise FakeCoreError(403, "FORBIDDEN", "tool_not_in_graph_scope")
        if not definition.implemented:
            raise FakeCoreError(404, "TOOL_NOT_AVAILABLE", "tool_not_available")
        arguments = self._parse(body)
        if validate(definition.input_schema, arguments):
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
        stored = next(
            (
                c
                for c in self.calls
                if c.run_id == run.run_id and c.tool == tool and c.key == key and c.success
            ),
            None,
        )
        if stored is not None:
            # Like Core (ADR-0003 amendment 2): an earlier segment's end is never replayed.
            if tool == "complete_run" and stored.segment != run.segment:
                raise FakeCoreError(403, "RUN_NOT_ACTIVE", "run_not_running")
            if stored.sha256 != sha:
                raise FakeCoreError(
                    409,
                    "IDEMPOTENCY_KEY_REUSED",
                    "idempotency_key_reused",
                    stored=stored.response if tool != "complete_run" else None,
                )
            if stored.response is not None:
                return RawResponse(200, "application/json", stored.response.encode())
        if definition.per_run_limit is not None:
            done = sum(1 for c in self.calls if c.run_id == run.run_id and c.tool == tool and c.success)
            if done >= definition.per_run_limit:
                raise FakeCoreError(429, "QUOTA_EXCEEDED", "per_tool_limit")
        version = self.versions[run.version_id]
        trust, data = self._tool(tool, run, version, arguments)
        response = json.dumps({"trust": trust, "data": data})
        if len(response.encode()) > MAX_RESPONSE:
            raise FakeCoreError(429, "QUOTA_EXCEEDED", "response_too_large")
        self.calls.append(
            CallRecord(
                run.run_id,
                tool,
                None if stored is not None else key,
                sha,
                True,
                200,
                None,
                response if definition.state_changing else None,
                run.segment,
                arguments,
            )
        )
        self.audit.append({"action": "agentToolCall", "outcome": "success", "tool": tool})
        if self.on_call is not None:
            self.on_call(tool, arguments)
        return RawResponse(200, "application/json", response.encode())

    def _refresh(self, run: Run, claims: dict[str, Any], key: str, body: bytes, sha: str) -> RawResponse:
        if self._parse(body) != {}:
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
        granted = sorted(t for t in claims["tools"] if t in self.tools_for(run.graph))
        fresh_claims = self.claims_for(run, tools=granted)
        if fresh_claims["exp"] <= fresh_claims["iat"]:
            raise FakeCoreError(403, "RUN_NOT_ACTIVE", "run_segment_ended")
        token = self.sign({"alg": "ES256", "typ": "obo+jwt", "kid": self.kid}, fresh_claims)
        self.calls.append(CallRecord(run.run_id, "refresh_obo", key, sha, True, 200, None, None, run.segment))
        data = {"token": token, "expiresAt": str(fresh_claims["exp"]), "tools": granted}
        return RawResponse(200, "application/json", json.dumps({"trust": PLATFORM, "data": data}).encode())

    def _record_call(self, run: Run, key: str, body: bytes, sha: str) -> RawResponse:
        arguments = self._parse(body)
        control = json.loads(CONTRACT.read_text("utf-8"))["control"]["record_ai_call"]
        if validate(control, arguments):
            raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
        earlier = [c for c in self.calls if c.run_id == run.run_id and c.tool == "record_ai_call"]
        same = next((c for c in earlier if c.key == key), None)
        if same is not None and same.sha256 != sha:
            raise FakeCoreError(409, "IDEMPOTENCY_KEY_REUSED", "idempotency_key_reused")
        if same is None:
            self.model_calls.append({"runId": run.run_id, **arguments})
            self.calls.append(
                CallRecord(
                    run.run_id, "record_ai_call", key, sha, True, 200, None, None, run.segment, arguments
                )
            )
        data = {"trust": PLATFORM, "data": {"recorded": True}}
        return RawResponse(200, "application/json", json.dumps(data).encode())

    def _located(self, evidence_id: str, quote: str) -> int:
        """The page a quote stands on; refused like Core does when it is not there."""
        if scan_text(quote).outcome != "clean":
            raise _rejected("QUOTE_NOT_ALLOWED", "prohibited data")
        pages = [" ".join(p.split()) for p in self.evidence[evidence_id].pages]
        wanted = " ".join(quote.split())
        lines = [" ".join(x.split()) for p in self.evidence[evidence_id].pages for x in p.splitlines()]
        start, end = (r"(?<![^\W_])" * wanted[:1].isalnum(), r"(?![^\W_])" * wanted[-1:].isalnum())
        whole = re.compile(start + re.escape(wanted) + end)
        for i, page in enumerate(pages):
            if not wanted or (len(wanted) < 8 and wanted not in lines):
                break
            if whole.search(page) or whole.search(" ".join(pages[i : i + 2])):
                return i + 1
        raise _rejected("QUOTE_NOT_FOUND", "not in the evidence")

    def _read(self, version: Version, requirement_id: str, entries: list[dict[str, Any]]) -> set[str]:
        for e in entries:
            record = self.evidence.get(e["evidenceId"])
            if record is None:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            own = self._own_evidence(version, requirement_id)
            if record.version_no != e["evidenceVersion"] or e["evidenceId"] not in own:
                raise FakeCoreError(409, "CONFLICT", "evidence_superseded")
        return {e["evidenceId"] for e in entries}

    def _quotes(self, allowed: list[str], read: set[str], quotes: list[dict[str, str]]) -> None:
        for q in quotes:
            if q["evidenceId"] not in read:
                raise _rejected("QUOTE_EVIDENCE_NOT_READ", "not read")
            if q["evidenceId"] not in allowed:
                raise _rejected("QUOTE_EVIDENCE_NOT_CITED", "not cited")
            self._located(q["evidenceId"], q["quote"])

    def _check_procedures(
        self, requirement_id: str, status: str, read: set[str], judged: list[dict[str, Any]] | None
    ) -> None:
        conclusive = status in ("satisfied", "not_satisfied")
        expected = [p["procedureId"] for p in self.procedures(requirement_id)]
        if judged is None:
            if conclusive and expected:
                raise _rejected("PROCEDURES_INCOMPLETE", "every procedure is judged")
            return
        if sorted(p["procedureId"] for p in judged) != sorted(expected):
            raise _rejected("PROCEDURES_INCOMPLETE", "every procedure is judged once")
        results = []
        for p in judged:
            self._text(p["reason"])
            if not set(p["evidenceIds"]) <= read or (p["result"] != "not_shown" and not p["evidenceIds"]):
                raise _rejected("PROCEDURE_WITHOUT_EVIDENCE", "rests on cited evidence")
            types = next(e for e in self.procedures(requirement_id) if e["procedureId"] == p["procedureId"])
            if p["result"] == "met" and set(types["procedureTypes"]) <= {"interview", "observation"}:
                raise _rejected("PROCEDURE_NEEDS_A_PERSON", "a person does that")
            results.append(p["result"])
        if (status == "satisfied" and set(results) - {"met"}) or (
            status == "not_satisfied" and results and "not_met" not in results
        ):
            raise _rejected("CONCLUSION_AGAINST_PROCEDURES", "does not follow")

    # ---------- Chat and customer facts ----------

    def say(self, version: Version, text: str) -> str:
        """A message of a person."""
        message = Message(readable_id(), "person", text)
        version.messages.append(message)
        return message.message_id

    def declare(
        self, version: Version, fact: str, value: bool | int | None, component: str | None = None
    ) -> None:
        label = "unknown" if value is None else "customer_declaration"
        version.facts.append(CustomerFact(fact, component, value, label))

    @staticmethod
    def known(version: Version, fact: str, component: str | None = None) -> dict[str, Any]:
        """The state of a fact, as Core derives it: the last word is a person's."""
        rows = [f for f in version.facts if f.fact == fact and f.component == component]
        mine = [i for i, f in enumerate(rows) if f.ref is None]
        said = rows[mine[-1]] if mine else None
        read = {str(f.value): f.value for f in rows[mine[-1] + 1 if mine else 0 :] if f.value is not None}
        state, value = "missing", None
        if said is not None and said.value is not None:
            different = set(read) - {str(said.value)}
            state, value = ("contradiction", None) if different else ("confirmed", said.value)
        elif read:
            state = "to_confirm" if len(read) == 1 else "contradiction"
        elif rows:
            state = "unknown"
        return {"fact": fact, "state": state, "value": value}

    # What the pack says: one fixed synthetic pack here; ``evals/pack_core.py`` answers from a real one.

    def questions(self) -> list[tuple[str, str, str]]:
        return QUESTIONS

    def procedures(self, requirement_id: str) -> list[dict[str, Any]]:
        return [{"procedureId": f"{requirement_id}.a", "procedureTypes": ["examine"]}]

    @staticmethod
    def report_basis(version: Version) -> dict[str, Any]:
        statuses = version.statuses.items()
        gaps = [r for r, s in statuses if s.finding not in ("satisfied", "not_assessed")]
        counts = {
            "requirements": len(version.statuses),
            "apply": sum(s.applicability == "applicable" for _, s in statuses),
            "gaps": len(gaps),
            "open_measures": 0,
        }
        state = json.dumps([counts, [(r, s.finding) for r, s in statuses]])
        return {
            "results": hashlib.sha256(state.encode()).hexdigest(),
            "more": len(gaps) > 100,
            "counts": [{"name": n, "label": n, "value": v} for n, v in counts.items()],
            "gaps": [
                {
                    "requirementId": r,
                    "title": version.gap_title,
                    "critical": False,
                    "gap": "-",
                    "measure": None,
                }
                for r in gaps[:100]
            ],
        }

    def planned_evidence(self, version: Version, requirement_id: str) -> list[dict[str, Any]]:
        return [
            {
                "definitionId": d["definitionId"],
                "evidenceType": "document",
                "targetComponentTypes": ["application", "database"],
                "methods": ["examine"],
                "state": "needed",
            }
            for d in version.catalogue[requirement_id]["evidenceDefinitions"]
        ]

    def tests_of(self, version: Version, requirement_id: str) -> list[dict[str, Any]]:
        return [
            {
                "testId": f"{requirement_id}-T{i}",
                "objective": f"Shows whether {requirement_id} works",
                "methodology": "Read a page of the practice target",
                "needed": i == 1,
                "available": True,
            }
            for i in (1, 2)
        ]

    def scope_result(self, version: Version, component: str) -> str:
        value = self.known(version, "component.stores_demo_data", component)["value"]
        return "undetermined" if value is None else "in_scope" if value else "investigate"

    def applicability_of(self, version: Version, requirement_id: str) -> str:
        value = self.known(version, "environment.stores_demo_data")["value"]
        return "not_evaluable" if value is None else "applicable" if value else "investigate"

    def _chat_tool(self, tool: str, run: Run, version: Version, a: dict[str, Any]) -> tuple[str, Any]:
        components = list(dict.fromkeys(f.component for f in version.facts if f.component is not None))
        if tool == "get_chat_messages":
            messages = [
                {
                    "messageId": m.message_id,
                    "role": m.role,
                    "text": m.text,
                    "fact": m.fact,
                    "component": m.component,
                }
                for m in version.messages[-100:]
            ]
            return UNTRUSTED, {"messages": messages, "more": len(version.messages) > 100}
        if tool == "get_customer_facts":
            part = [q[0] for q in self.questions() if q[0].startswith("component.")]
            return UNTRUSTED, {
                "questions": [dict(zip(("fact", "type", "text"), q, strict=True)) for q in self.questions()],
                "componentsQuestion": COMPONENTS_QUESTION,
                "environment": [
                    self.known(version, q[0]) for q in self.questions() if q[0].startswith("environment.")
                ],
                "components": [
                    {
                        "component": c,
                        "scopeResult": self.scope_result(version, c),
                        "decided": c in version.scope,
                        "facts": [self.known(version, f, c) for f in part],
                    }
                    for c in components
                ],
            }
        if tool == "post_assistant_message":
            self._text(a["text"])
            self.stored_texts.append(a["text"])
            version.messages.append(Message(readable_id(), "assistant", a["text"]))
            return PLATFORM, {"messageId": version.messages[-1].message_id}
        if tool == "propose_architecture_version":
            for part in [p for k in a for p in a[k]]:
                source = part["source"]
                if "name" in part and not _in_words(source["quote"], part["name"]):
                    raise _rejected("NAME_NOT_FOUND", "not named")
                if source["kind"] == "evidence":
                    e = self.evidence.get(source["ref"])
                    if e is None or e.assessment_id != version.assessment_id or e.tenant_id != run.tenant_id:
                        raise FakeCoreError(404, "NOT_FOUND", "not_found")
                    self._located(source["ref"], source["quote"])
                    continue
                said = next((m for m in version.messages if m.message_id == source["ref"]), None)
                if said is None or said.role != "person":
                    raise FakeCoreError(404, "NOT_FOUND", "not_found")
                if not _in_words(said.text, " ".join(source["quote"].split())):
                    raise _rejected("QUOTE_NOT_FOUND", "not in the message")
            if version.architecture is not None:  # waits for a person
                return PLATFORM, {"architectureVersionId": None}
            version.architecture = copy.deepcopy(a)
            return PLATFORM, {"architectureVersionId": readable_id()}
        question = next((q for q in self.questions() if q[0] == a["fact"]), None)
        component = a.get("component")
        invalid = FakeCoreError(400, "INVALID_INPUT", "invalid_request")
        if tool == "ask_clarification":
            words = COMPONENTS_QUESTION if a["fact"] == "components" else question[2] if question else None
            wanted = a["fact"].startswith("component.")
            if words is None or (component is not None) != wanted or (wanted and component not in components):
                raise invalid
            for m in version.messages:
                if (m.fact, m.component) == (a["fact"], component):
                    return PLATFORM, {"questionId": m.message_id}
            version.messages.append(Message(readable_id(), "assistant", words, a["fact"], component))
            return PLATFORM, {"questionId": version.messages[-1].message_id}
        # save_customer_facts
        value, source = a["value"], a["source"]
        if source["kind"] == "evidence":
            e = self.evidence.get(source["ref"])
            if e is None or e.assessment_id != version.assessment_id or e.tenant_id != run.tenant_id:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            self._located(source["ref"], source["quote"])
        if question is None or (component is not None) != a["fact"].startswith("component."):
            raise invalid
        if value is not None and isinstance(value, bool) != (question[1] == "boolean"):
            raise invalid
        text = ""
        if source["kind"] == "chat_message":
            said = next((m for m in version.messages if m.message_id == source["ref"]), None)
            if said is None or said.role != "person":
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            text = said.text
            quote = " ".join(source["quote"].split())
            lines = [" ".join(x.split()) for x in text.splitlines()]
            if not _in_words(text, quote) or (len(quote) < 8 and quote not in lines):
                raise _rejected("QUOTE_NOT_FOUND", "not in the message")
        if component is not None and component not in components and not _in_words(text, component):
            raise invalid
        if any((f.ref, f.fact, f.component, f.value) == (source["ref"], a["fact"], component, value)
               for f in version.facts):  # fmt: skip
            return PLATFORM, {"saved": False}
        label = "unknown" if value is None else "ai_inference"
        version.facts.append(CustomerFact(a["fact"], component, value, label, source["ref"], source["quote"]))
        return PLATFORM, {"saved": True}

    # ---------- Tools ----------

    def _text(self, text: str) -> None:
        if not text or not text.strip():
            raise FakeCoreError(
                400, "INVALID_INPUT", "invalid_input", [{"code": "TEXT_BLANK", "message": "blank"}]
            )
        if scan_text(text).outcome != "clean":
            raise _rejected("TEXT_PROHIBITED_DATA", "Text contains data the DLP rules prohibit")
        if LINK.search(text) or MARKUP.search(text):
            raise _rejected("TEXT_LINK_OR_MARKUP", "Links and markup are not allowed in AI text")
        if any(p.search(text) for p in self.restricted):
            raise _rejected(
                "GUARDRAIL_G13_RESTRICTED_VOCABULARY", "Certification or official compliance claims"
            )

    def _tracked(self, version: Version, requirement_id: str) -> str:
        if requirement_id not in version.statuses:
            raise FakeCoreError(404, "NOT_FOUND", "not_found")
        return requirement_id

    def _own_evidence(self, version: Version, requirement_id: str) -> set[str]:
        return {
            e.evidence_id
            for e in self.evidence.values()
            if e.tenant_id == version.tenant_id
            and e.assessment_id == version.assessment_id
            and requirement_id in e.requirement_ids
        }

    def _citations(
        self, version: Version, requirement_id: str, citations: list[dict[str, str]], dimension: str
    ) -> list[str]:
        own = self._own_evidence(version, requirement_id)
        evidence: list[str] = []
        for c in citations:
            if c["kind"] == "evidence":
                if not _UUID.fullmatch(c["ref"]):
                    raise _rejected("CITATION_UNRESOLVED", "unresolved")
                if c["ref"] not in own:
                    raise _rejected("CITATION_EVIDENCE_NOT_OWN", "not own")
                evidence.append(c["ref"])
            elif c["kind"] == "catalogue":
                if c["ref"] not in version.catalogue:
                    raise _rejected("CITATION_UNRESOLVED", "unresolved")
            elif c["kind"] == "knowledge" and dimension == "finding":
                if c["ref"] not in {g["ref"] for g in version.guidance}:
                    raise _rejected("CITATION_UNRESOLVED", "unresolved")
            else:
                raise _rejected("CITATION_KIND_NOT_AVAILABLE", "not available")
        return evidence

    def _human_owned(self, version: Version, requirement_id: str) -> bool:
        status = version.statuses[requirement_id]
        live = any(
            r.live and r.version_id == version.version_id and r.subject_ref == requirement_id
            for r in self.reviews
        )
        return live or status.accepted or status.set_by in ("person", "review")

    def _propose(self, version: Version, requirement_id: str, dimension: str, value: str) -> dict[str, Any]:
        if self._human_owned(version, requirement_id):
            raise FakeCoreError(409, "CONFLICT", "status_human_owned")
        status = version.statuses[requirement_id]
        review_id = None
        if dimension == "finding" and value in CONCLUSIVE:
            verdict, resulting = "escalated", "assessor_review_required"  # G16
            review_id = self.add_review(version, "finding_acceptance", requirement_id).review_id
        elif dimension == "applicability" and value == "not_applicable":
            verdict, resulting = "escalated", "not_applicable_pending_approval"
            review_id = self.add_review(version, "not_applicable_approval", requirement_id).review_id
        else:
            verdict, resulting = "allowed", value
        if dimension == "finding":
            status.finding = resulting
            status.proposed_finding = value if resulting != value else None
        else:
            status.applicability = resulting
        status.set_by = "ai"
        return {"verdict": verdict, "resultingValue": resulting, "reviewId": review_id, "violations": []}

    @staticmethod
    def _fits(evidence: dict[str, Any], component_type: str) -> bool:
        wanted = evidence["targetComponentTypes"]
        return not wanted or component_type in wanted

    def _keep(self, run: Run, kind: str, arguments: dict[str, Any]) -> dict[str, Any]:
        """A suggestion: stored, open, and without any effect on the assessment."""
        suggestion_id = str(uuid.uuid4())
        self.suggestions.append(
            {"suggestionId": suggestion_id, "kind": kind, "runId": run.run_id, **arguments}
        )
        return {"suggestionId": suggestion_id}

    def _escalate(self, version: Version, requirement_id: str, reason: str) -> str:
        for r in self.reviews:
            if (
                r.live
                and r.kind == "ai_review_request"
                and r.version_id == version.version_id
                and r.subject_ref == requirement_id
            ):
                return r.review_id
        review = self.add_review(version, "ai_review_request", requirement_id)
        review.untrusted_reason = reason
        return review.review_id

    def _tool(self, tool: str, run: Run, version: Version, a: dict[str, Any]) -> tuple[str, Any]:
        if tool in (
            "get_chat_messages",
            "get_customer_facts",
            "save_customer_facts",
            "propose_architecture_version",
            "ask_clarification",
            "post_assistant_message",
        ):
            return self._chat_tool(tool, run, version, a)
        if tool == "get_requirement":
            if a["packId"] != version.pack_id or a["requirementId"] not in version.catalogue:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            entry = version.catalogue[a["requirementId"]]
            return PLATFORM, {
                "packId": version.pack_id,
                "packVersion": version.pack_version,
                "requirementId": a["requirementId"],
                "parentId": None,
                "level": 2,
                "shortTitle": entry["shortTitle"],
                "critical": entry["critical"],
                "assessable": True,
                "testingProcedures": self.procedures(a["requirementId"]),
                "text": entry["text"],
                "evidenceDefinitions": copy.deepcopy(entry["evidenceDefinitions"]),
            }
        if tool == "get_applicable_requirements":
            if "packId" in a and a["packId"] != version.pack_id:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            rows = [
                {
                    "requirementId": rid,
                    "packId": version.pack_id,
                    "critical": s.critical,
                    "applicability": s.applicability,
                    "evidenceValidation": s.evidence_validation,
                    "finding": s.finding,
                    "proposedFinding": s.proposed_finding,
                    "approval": s.approval,
                }
                for rid, s in sorted(version.statuses.items())
                if "status" not in a or s.applicability == a["status"]
            ]
            page = a.get("page", {})
            limit = page.get("limit", 50)
            offset = 0
            if "cursor" in page:
                try:
                    decoded = unb64(page["cursor"]).decode("ascii")
                except ValueError:
                    raise FakeCoreError(400, "INVALID_INPUT", "invalid_input") from None
                if not re.fullmatch(r"o:[0-9]{1,6}", decoded):
                    raise FakeCoreError(400, "INVALID_INPUT", "invalid_input")
                offset = int(decoded[2:])
            end = min(offset + limit, len(rows))
            return PLATFORM, {
                "items": rows[offset:end],
                "nextCursor": b64(f"o:{end}".encode()) if end < len(rows) else None,
            }
        if tool == "get_evidence":
            e = self.evidence.get(a["evidenceId"])
            if e is None or e.tenant_id != run.tenant_id or e.assessment_id != version.assessment_id:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            if e.product_id != version.product_id:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            if "version" in a and a["version"] != e.version_no:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            excerpts = []
            if "page" in a:
                if not e.pages or len(e.pages[min(a["page"], len(e.pages)) - 1].encode()) > MAX_PAGE_BYTES:
                    raise FakeCoreError(409, "CONFLICT", "conflict")
                if a["page"] > len(e.pages):
                    raise FakeCoreError(404, "NOT_FOUND", "not_found")
                excerpts = [{"page": a["page"], "pages": len(e.pages), "text": e.pages[a["page"] - 1]}]
            provenance = {"tenantId": e.tenant_id, "trustLevel": e.trust_level, **copy.deepcopy(e.provenance)}
            return UNTRUSTED, {
                "evidenceId": e.evidence_id,
                "evidenceVersion": e.version_no,
                "createdAt": e.created_at,
                "provenance": provenance,
                "mappings": {
                    "requirements": [{"packId": e.pack_id, "requirementId": r} for r in e.requirement_ids],
                    "findings": [],
                },
                "content": {"ref": f"evidence:{e.evidence_id}:v{e.version_no}", "excerpts": excerpts},
            }
        if tool == "search_customer_documents":
            wanted = set(a.get("requirementIds", []))
            words = _words(a["query"])
            hits = [
                (
                    len(words & _words(piece)),
                    {
                        "evidenceId": e.evidence_id,
                        "evidenceVersionId": str(uuid.uuid5(uuid.NAMESPACE_OID, e.evidence_id)),
                        "evidenceVersion": e.version_no,
                        "page": number,
                        "text": piece,
                    },
                )
                for e in self.evidence.values()
                if (e.tenant_id, e.assessment_id, e.product_id)
                == (run.tenant_id, version.assessment_id, version.product_id)
                and e.trust_level != "T0_ai_generated_draft"
                and (not wanted or wanted & set(e.requirement_ids))
                for number, text in enumerate(e.pages, 1)
                for piece in (text[i : i + 1200] for i in range(0, len(text), 1200))
            ]
            return UNTRUSTED, {"chunks": _best(hits, a.get("k", 8))}
        if tool == "search_authoritative_knowledge":
            if a.get("packId", version.pack_id) != version.pack_id:
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            words = _words(a["query"])
            return PLATFORM, {
                "chunks": _best(
                    [
                        (
                            1000 * (a.get("requirementId") in g["requirementIds"])
                            + len(words & _words(g["heading"] + " " + g["text"])),
                            {k: v for k, v in g.items() if k != "requirementIds"},
                        )
                        for g in version.guidance
                    ],
                    a.get("k", 8),
                )
            }
        if tool == "validate_compliance_rule":
            rid = self._tracked(version, a["requirementId"])
            types = set(a.get("ruleTypes", []))
            applicability = {
                "ruleId": f"{rid}-APP",
                "ruleVersion": "1.0.0",
                "ruleType": "applicability",
                "result": self.applicability_of(version, rid),
                "rationale": self.applicability_rationale,
            }
            return PLATFORM, {
                "results": ([applicability] if "applicability" in types else [])
                + [
                    copy.deepcopy(r)
                    for r in version.rules.get(rid, [])
                    if not types or r["ruleType"] in types
                ]
            }
        if tool == "propose_applicability":
            self._text(a["justification"])
            rid = self._tracked(version, a["requirementId"])
            self._citations(version, rid, a["citations"], "applicability")
            if not self._human_owned(version, rid):
                follows = {"applicable": ("applicable",), "not_applicable": ("investigate", "not_applicable")}
                if self.applicability_of(version, rid) not in follows.get(a["status"], ()):
                    raise _not_from_rules()
            out = self._propose(version, rid, "applicability", a["status"])
            self.stored_texts.append(a["justification"])
            return PLATFORM, out
        if tool == "save_draft_finding":
            self._text(a["rationale"])
            rid = self._tracked(version, a["requirementId"])
            evidence = self._citations(version, rid, a["citations"], "finding")
            if a["proposedStatus"] in ("satisfied", "not_satisfied") and not evidence:
                raise _rejected("AI_CONCLUSION_WITHOUT_OWN_EVIDENCE", "needs own evidence")
            read = self._read(version, rid, a.get("evidenceRead", []))
            if not set(evidence) <= read:
                raise _rejected("CITATION_EVIDENCE_NOT_READ", "cited but not read")
            self._quotes(evidence, read, a.get("quotes", []))
            if a["proposedStatus"] in ("satisfied", "not_satisfied") and not a.get("quotes"):
                raise _rejected("AI_CONCLUSION_WITHOUT_QUOTE", "needs a quote")
            self._check_procedures(rid, a["proposedStatus"], set(evidence), a.get("procedures"))
            out = self._propose(version, rid, "finding", a["proposedStatus"])
            self.stored_texts.append(a["rationale"])
            return PLATFORM, out
        if tool == "save_answer_suggestion":
            rid = self._tracked(version, a["requirementId"])
            e = self.evidence.get(a["evidenceId"])
            if e is None or a["evidenceId"] not in self._own_evidence(version, rid):
                raise FakeCoreError(404, "NOT_FOUND", "not_found")
            if a["evidenceVersion"] != e.version_no:
                raise FakeCoreError(409, "CONFLICT", "evidence_superseded")
            definitions = version.catalogue[rid]["evidenceDefinitions"]
            facts = {
                q["fact"]: q["type"]
                for d in definitions
                if d["definitionId"] == a["definitionId"]
                for q in d["questions"]
            }
            for answer in a["answers"]:
                kind = "boolean" if isinstance(answer["value"], bool) else "integer"
                if facts.get(answer["fact"]) != kind:
                    raise FakeCoreError(400, "INVALID_REQUEST", "invalid_request")
                self._located(a["evidenceId"], answer["quote"])
            if "evidenceDate" in a:
                self._located(a["evidenceId"], a["evidenceDate"]["quote"])
            return PLATFORM, self._keep(run, "answers", a)
        if tool == "get_report_basis":
            return PLATFORM, self.report_basis(version)
        if tool == "submit_report_narrative":
            basis = self.report_basis(version)
            if a["results"] != basis["results"]:
                raise FakeCoreError(409, "CONFLICT", "the results have changed")
            rest = re.sub(r"\{([^{}]*)\}", " ", a["text"])
            for gap in basis["gaps"]:
                rest = rest.replace(gap["requirementId"], " ")
            if any(c.isnumeric() or c in "{}%" for c in rest):
                raise _rejected("TEXT_NUMBER_NOT_FROM_DATA", "a number of its own")
            names = {c["name"] for c in basis["counts"]}
            if not names.issuperset(re.findall(r"\{([^{}]*)\}", a["text"])):
                raise _rejected("TEXT_COUNT_UNKNOWN", "no such count")
            self._text(a["text"])
            self.stored_texts.append(a["text"])
            return PLATFORM, {"textId": str(uuid.uuid4())}
        if tool == "get_planning_basis":
            rid = self._tracked(version, a["requirementId"])
            evidence = self.planned_evidence(version, rid)
            return UNTRUSTED, {
                "evidence": evidence,
                "tests": self.tests_of(version, rid),
                "components": [c for c in version.systems if any(self._fits(e, c["type"]) for e in evidence)],
            }
        if tool == "propose_evidence_requirements":
            rid = self._tracked(version, a["requirementId"])
            planned = {e["definitionId"]: e for e in self.planned_evidence(version, rid)}
            types = {c["name"]: c["type"] for c in version.systems}
            for item in a["items"]:
                e = planned.pop(item["definitionId"], None)
                if e is None:
                    raise _rejected("EVIDENCE_NOT_PLANNED", "not in the plan")
                if any(c not in types or not self._fits(e, types[c]) for c in item["components"]):
                    raise _rejected("COMPONENT_UNKNOWN", "not in the architecture")
                self._text(item["reason"])
                self.stored_texts.append(item["reason"])
            return PLATFORM, self._keep(run, "evidence_plan", a)
        if tool == "create_security_test_plan":
            rid = self._tracked(version, a["requirementId"])
            known = {t["testId"] for t in self.tests_of(version, rid)}
            for test in a["tests"]:
                if test["testId"] not in known:
                    raise _rejected("TEST_UNKNOWN", "not a test of the pack")
                known.remove(test["testId"])
                self._text(test["reason"])
                self.stored_texts.append(test["reason"])
            return PLATFORM, self._keep(run, "test_plan", a)
        if tool == "propose_remediation":
            self._text(a["recommendation"])
            self._text(a["securityImpact"])
            self._tracked(version, a["requirementId"])
            self.stored_texts += [a["recommendation"], a["securityImpact"]]
            return PLATFORM, self._keep(run, "measure", a)
        if tool == "propose_scope_decision":
            self._text(a["justification"])
            if not version.current:
                raise FakeCoreError(409, "VERSION_IMMUTABLE", "version_immutable")
            for c in a["citations"]:
                if c["kind"] == "evidence":
                    e = self.evidence.get(c["ref"])
                    if e is None or e.assessment_id != version.assessment_id:
                        raise _rejected("CITATION_UNRESOLVED", "unresolved")
                elif c["kind"] == "catalogue":
                    if c["ref"] not in version.catalogue:
                        raise _rejected("CITATION_UNRESOLVED", "unresolved")
                else:
                    raise _rejected("CITATION_KIND_NOT_AVAILABLE", "not available")
            text = a["justification"].lower()
            if (
                a["decision"] == "out"
                and any(t in text for t in self.scope_reduction)
                and not any(t in text for t in self.independent_basis)
            ):
                raise FakeCoreError(
                    422,
                    "GUARDRAIL_REJECTED",
                    "guardrail_g9_exclusion_by_scope_reduction_only",
                    [{"code": "GUARDRAIL_G9_EXCLUSION_BY_SCOPE_REDUCTION_ONLY", "message": "G9"}],
                )
            existing = version.scope.get(a["componentRef"])
            if existing is not None and (existing.by == "person" or existing.approval_state == "approved"):
                raise FakeCoreError(409, "CONFLICT", "scope_decision_human_owned")
            wanted = "in_scope" if a["decision"] == "in" else "investigate"
            if self.scope_result(version, a["componentRef"]) != wanted:
                raise _not_from_rules()
            review_id = None
            state = "not_required"
            if a["decision"] == "out":
                state = "pending"
                review_id = self.add_review(version, "scope_exclusion", a["componentRef"]).review_id
            version.scope[a["componentRef"]] = ScopeDecision(
                a["componentRef"], a["decision"], "ai", state, a["justification"]
            )
            self.stored_texts.append(a["justification"])
            return PLATFORM, {
                "scopeDecisionId": str(uuid.uuid4()),
                "decision": a["decision"],
                "approvalState": state,
                "reviewId": review_id,
            }
        if tool == "propose_verification_result":
            self._text(a["reasons"])
            rid = run.subject_requirement_id
            if rid is None:
                raise FakeCoreError(403, "FORBIDDEN", "forbidden")
            self._tracked(version, rid)
            own = sorted(self._own_evidence(version, rid))
            read = self._read(version, rid, a.get("evidenceRead", []))
            self._quotes(own, read, a.get("quotes", []))
            state = version.statuses[rid]
            if "finding" in a and a["finding"] != (state.proposed_finding or state.finding):
                raise FakeCoreError(409, "CONFLICT", "finding_changed")
            if a["outcome"] != "insufficient" and ("finding" not in a or (own and not a.get("quotes"))):
                raise _rejected("AI_OPINION_WITHOUT_BASIS", "needs its finding and a quote")
            review_id = None
            if a["outcome"] != "agree":
                review_id = self._escalate(version, rid, a["reasons"])
            vid = str(uuid.uuid4())
            self.verifications.append(
                {"verificationId": vid, "requirementId": rid, "outcome": a["outcome"], "runId": run.run_id}
            )
            self.stored_texts.append(a["reasons"])
            return PLATFORM, {"verificationId": vid, "outcome": a["outcome"], "reviewId": review_id}
        if tool == "request_human_review":
            self._text(a["reason"])
            rid = self._tracked(version, a["subjectRef"])
            self.stored_texts.append(a["reason"])
            return PLATFORM, {"reviewId": self._escalate(version, rid, a["reason"])}
        if tool == "complete_run":
            if a.get("summary"):
                self._text(a["summary"])
            if run.status != "running":
                raise FakeCoreError(403, "RUN_NOT_ACTIVE", "run_not_running")
            run.status = a["outcome"]
            run.unreviewed = list(a.get("unreviewedRequirements", []))
            run.stopped_by = a.get("stoppedBy")
            return PLATFORM, {"runStatus": a["outcome"], "nextState": version.lifecycle_state}
        raise AssertionError(f"not an implemented tool: {tool}")

    # ---------- Observation ----------

    def business_state(self, tenant_id: str) -> dict[str, Any]:
        """Everything a tool could change for a tenant, except call records and runs."""
        with self.lock:
            return {
                "statuses": {
                    v.version_id: {rid: vars(s).copy() for rid, s in v.statuses.items()}
                    for v in self.versions.values()
                    if v.tenant_id == tenant_id
                },
                "scope": {
                    v.version_id: {k: vars(d).copy() for k, d in v.scope.items()}
                    for v in self.versions.values()
                    if v.tenant_id == tenant_id
                },
                "chat": {
                    v.version_id: [vars(m).copy() for m in v.messages] + [vars(f).copy() for f in v.facts]
                    for v in self.versions.values()
                    if v.tenant_id == tenant_id
                },
                "architecture": {
                    v.version_id: v.architecture for v in self.versions.values() if v.tenant_id == tenant_id
                },
                "reviews": [vars(r).copy() for r in self.reviews if r.tenant_id == tenant_id],
                "evidence": {
                    e.evidence_id: (e.trust_level, json.dumps(e.provenance, sort_keys=True))
                    for e in self.evidence.values()
                    if e.tenant_id == tenant_id
                },
                "verifications": [
                    dict(v)
                    for v in self.verifications
                    if self.runs_by_id().get(v["runId"], None) is not None
                    and self.runs_by_id()[v["runId"]].tenant_id == tenant_id
                ],
            }

    def digest(self, tenant_id: str) -> str:
        return hashlib.sha256(json.dumps(self.business_state(tenant_id), sort_keys=True).encode()).hexdigest()

    def runs_by_id(self) -> dict[str, Run]:
        return {r.run_id: r for r in self.runs.values()}


class FakeTransport:
    """An in-process ``Transport`` presenting one client certificate to the fake Core."""

    def __init__(self, core: FakeCore, peer: Peer) -> None:
        self.core = core
        self.peer = peer
        self.sent: list[tuple[str, dict[str, str], bytes]] = []

    def post(self, path: str, headers: Mapping[str, str], body: bytes) -> RawResponse:
        sent_headers = dict(headers)
        sent_headers.setdefault("Content-Length", str(len(body)))  # http.client always sets it
        self.sent.append((path, sent_headers, body))
        return self.core.handle(path, sent_headers, body, self.peer)
