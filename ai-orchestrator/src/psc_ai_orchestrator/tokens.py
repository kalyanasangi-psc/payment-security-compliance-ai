"""OBO tokens held in memory only (ADR-0018 rev 3, amendment 1).

A token is kept in a :class:`TokenStore` keyed by thread id and nowhere else: never in LangGraph
``configurable``, state, metadata, checkpoints or logs. :class:`OboToken` hides its value from
``repr``/``str`` and refuses to be pickled or copied into a serialiser, so an accidental write fails
instead of leaking.

Core verifies its signature on every tool call. The AI service verifies it too when a token arrives,
if Core's public key is configured (required outside local/test). It reads the claims only to check
that a start or resume matches the token (thread, graph, assessment version), to find the tenant for
checkpoint encryption, and to know when to refresh. Claims never grant anything here.
"""

from __future__ import annotations

import base64
import re
import threading
import time
from dataclasses import dataclass
from typing import Any, NoReturn

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from cryptography.hazmat.primitives.serialization import load_pem_public_key

from psc_ai_orchestrator import ids, jsonutil

# Core's compact form (OboFormat.COMPACT) and size bound.
_COMPACT = re.compile(r"^[A-Za-z0-9_-]{2,1024}\.[A-Za-z0-9_-]{2,6000}\.[A-Za-z0-9_-]{86}$")
MAX_LENGTH = 8192
# ES256 (ADR-0018 amendment 3): r then s, 32 bytes each.
_ALG = "ES256"
_SIGNATURE_BYTES = 64


class TokenError(ValueError):
    """The token is malformed or does not match the run (the message never contains the token)."""


@dataclass(frozen=True, slots=True)
class Claims:
    tenant: str
    thread_id: str
    graph: str
    assessment_version_id: str
    tools: tuple[str, ...]
    segment: int
    issued_at: int
    expires_at: int


def _b64(part: str) -> bytes:
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


def _claims(value: str) -> Claims:
    if len(value) > MAX_LENGTH or _COMPACT.fullmatch(value) is None:
        raise TokenError("token is not a compact JWS")
    try:
        header: Any = jsonutil.loads(_b64(value.split(".")[0]))
    except (jsonutil.StrictJsonError, ValueError) as e:
        raise TokenError("token header is not strict JSON") from e
    # Core's header is exactly alg, typ and kid; anything critical (crit) is refused outright.
    if not isinstance(header, dict) or "crit" in header or set(header) - {"alg", "typ", "kid"}:
        raise TokenError("token header is not Core's")
    try:
        payload: Any = jsonutil.loads(_b64(value.split(".")[1]))
    except (jsonutil.StrictJsonError, ValueError) as e:
        raise TokenError("token claims are not strict JSON") from e
    if not isinstance(payload, dict):
        raise TokenError("token claims are not an object")
    try:
        tools = payload.get("tools")
        if not isinstance(tools, list) or not all(
            isinstance(t, str) and ids.TOOL.fullmatch(t) for t in tools
        ):
            raise TokenError("token tools are malformed")
        numbers = [payload.get(k) for k in ("seg", "iat", "exp")]
        if not all(isinstance(n, int) and not isinstance(n, bool) and n > 0 for n in numbers):
            raise TokenError("token times are malformed")
        graph = payload.get("graph")
        if not isinstance(graph, str) or ids.GRAPH.fullmatch(graph) is None:
            raise TokenError("token graph is malformed")
        return Claims(
            tenant=ids.require_uuid(payload.get("tenant"), "tenant"),
            thread_id=ids.require_uuid(payload.get("threadId"), "threadId"),
            graph=graph,
            assessment_version_id=ids.require_uuid(payload.get("assessmentVersionId"), "assessmentVersionId"),
            tools=tuple(tools),
            segment=int(payload["seg"]),
            issued_at=int(payload["iat"]),
            expires_at=int(payload["exp"]),
        )
    except ValueError as e:
        if isinstance(e, TokenError):
            raise
        raise TokenError("token claims are malformed") from e


class OboToken:
    """A compact OBO JWS. Its value is available only through :meth:`bearer`."""

    __slots__ = ("_value", "claims")

    def __init__(self, value: str) -> None:
        if not isinstance(value, str):
            raise TokenError("token must be text")
        self.claims = _claims(value)
        self._value = value

    def bearer(self) -> str:
        """The ``Authorization`` header value. The only place the token leaves this object."""
        return "Bearer " + self._value

    def verify(self, keys: list[ec.EllipticCurvePublicKey]) -> bool:
        """Core's signature (ES256, ``typ=obo+jwt``, ``iss``/``aud``) under one of ``keys``.

        Optional in local/test; required elsewhere (``core.obo_public_key``), so that the tenant
        used to select checkpoint keys is Core's, not merely whatever the mTLS peer sent."""
        head, body, signature = self._value.split(".")
        try:
            header = jsonutil.loads(_b64(head))
            claims = jsonutil.loads(_b64(body))
            raw = _b64(signature)
        except (jsonutil.StrictJsonError, ValueError):
            return False
        if not isinstance(header, dict) or header.get("alg") != _ALG or header.get("typ") != "obo+jwt":
            return False
        if (
            not isinstance(claims, dict)
            or claims.get("iss") != "psc-core"
            or claims.get("aud") != "psc-internal-tools"
        ):
            return False
        if len(raw) != _SIGNATURE_BYTES:
            return False
        # The library takes DER; the token carries the two numbers side by side.
        half = _SIGNATURE_BYTES // 2
        der = encode_dss_signature(int.from_bytes(raw[:half]), int.from_bytes(raw[half:]))
        for key in keys:
            try:
                key.verify(der, f"{head}.{body}".encode("ascii"), ec.ECDSA(hashes.SHA256()))
                return True
            except InvalidSignature:
                continue
        return False

    def contains_in(self, text: str) -> bool:
        """True when ``text`` holds this token or its signature (scans in tests and guards)."""
        return self._value in text or self._value.rsplit(".", 1)[1] in text

    def expires_within(self, seconds: float, now: float | None = None) -> bool:
        return self.claims.expires_at - (time.time() if now is None else now) <= seconds

    def __repr__(self) -> str:
        return "OboToken(<redacted>)"

    __str__ = __repr__

    def __reduce__(self) -> NoReturn:
        raise TypeError("OBO tokens are never serialised")

    def __getstate__(self) -> NoReturn:
        raise TypeError("OBO tokens are never serialised")

    def __copy__(self) -> NoReturn:
        raise TypeError("OBO tokens are never copied")

    def __deepcopy__(self, memo: object) -> NoReturn:
        raise TypeError("OBO tokens are never copied")


class TokenStore:
    """Thread id -> current token, in memory only. Lost on restart: the run then waits for Core."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._tokens: dict[str, OboToken] = {}

    def put(self, thread_id: str, token: OboToken) -> None:
        if token.claims.thread_id != thread_id:
            raise TokenError("token is for another thread")
        with self._lock:
            self._tokens[thread_id] = token

    def replace(self, thread_id: str, current: OboToken, fresh: OboToken) -> bool:
        """Swap ``current`` for ``fresh`` unless Core already sent a newer token (resume)."""
        if fresh.claims.thread_id != thread_id:
            raise TokenError("token is for another thread")
        with self._lock:
            if self._tokens.get(thread_id) is not current:
                return False
            self._tokens[thread_id] = fresh
            return True

    def get(self, thread_id: str) -> OboToken | None:
        with self._lock:
            return self._tokens.get(thread_id)

    def drop(self, thread_id: str) -> None:
        with self._lock:
            self._tokens.pop(thread_id, None)

    def drop_if(self, thread_id: str, token: OboToken) -> None:
        """Drops ``token`` only if it is still the thread's current one (an execution never drops a
        token Core sent for a later segment; ADR-0003 amendment 2)."""
        with self._lock:
            if self._tokens.get(thread_id) is token:
                del self._tokens[thread_id]

    def drop_segment(self, thread_id: str, segment: int) -> None:
        """Drops the thread's token only if it belongs to ``segment``."""
        with self._lock:
            current = self._tokens.get(thread_id)
            if current is not None and current.claims.segment == segment:
                del self._tokens[thread_id]

    def __len__(self) -> int:
        with self._lock:
            return len(self._tokens)

    def __repr__(self) -> str:
        return f"TokenStore(<{len(self)} tokens>)"


def load_verification_keys(pem: bytes) -> list[ec.EllipticCurvePublicKey]:
    """Core's OBO verification key(s) from a PEM file (one or more PUBLIC KEY blocks, P-256)."""
    keys: list[ec.EllipticCurvePublicKey] = []
    marker = b"-----END PUBLIC KEY-----"
    for block in pem.split(marker):
        if b"-----BEGIN PUBLIC KEY-----" not in block:
            continue
        try:
            key = load_pem_public_key(block + marker)  # refuses a point that is not on the curve
        except (ValueError, UnsupportedAlgorithm) as e:
            raise TokenError("OBO verification keys must be P-256") from e
        if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
            raise TokenError("OBO verification keys must be P-256")
        keys.append(key)
    if not keys:
        raise TokenError("no OBO verification key in the file")
    return keys
