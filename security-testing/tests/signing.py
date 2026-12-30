"""Signs like Core."""

from __future__ import annotations

import base64
import json
import time
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature

from psc_testing.jobs import AUDIENCE, ISSUER, JOB_TYPE, LIST_TYPE, Signatures

JOB = UUID("00000000-0000-4000-8000-0000000000a1")
OTHER = "00000000-0000-4000-8000-0000000000b2"


class Signer:
    def __init__(self) -> None:
        self._key = ec.generate_private_key(ec.SECP256R1())
        self.signatures = Signatures("test-1", self._key.public_key())

    def sign(self, claims: dict[str, Any], kind: str = JOB_TYPE, kid: str = "test-1") -> str:
        header = {"alg": "ES256", "kid": kid, "typ": kind}
        text = ".".join(
            base64.urlsafe_b64encode(json.dumps(p).encode()).decode().rstrip("=") for p in (header, claims)
        )
        r, s = decode_dss_signature(self._key.sign(text.encode(), ec.ECDSA(hashes.SHA256())))
        signature = r.to_bytes(32, "big") + s.to_bytes(32, "big")
        return text + "." + base64.urlsafe_b64encode(signature).decode().rstrip("=")

    def list_claims(
        self, at: float, jobs: list[str] | None = None, everything: bool = False
    ) -> dict[str, Any]:
        claims = {"iss": ISSUER, "aud": AUDIENCE, "iat": int(at)}
        return {**claims, "jobs": jobs or [], "everything": everything}

    def list(self, at: float, jobs: list[str] | None = None, everything: bool = False) -> str:
        return self.sign(self.list_claims(at, jobs, everything), kind=LIST_TYPE)


def job_claims(**change: Any) -> dict[str, Any]:  # noqa: ANN401
    now = time.time()
    claims: dict[str, Any] = {
        "jti": str(JOB),
        "iss": ISSUER,
        "aud": AUDIENCE,
        "tenant": OTHER,
        "assessmentVersionId": OTHER,
        "planId": OTHER,
        "planDigest": "a" * 64,
        "authzRecordId": OTHER,
        "authzDocSha256": "b" * 64,
        "testId": "SDS-T-TLS",
        "toolId": "psc-web-check",
        "toolVersion": "psc-web-check-1.0.0",
        "imageDigest": "sha256:" + "c" * 64,
        "profileId": "tls-default",
        "targets": [{"kind": "l7_host", "host": "practice.psc.test", "ports": [8443], "proofId": OTHER}],
        "window": {
            "notBefore": datetime.fromtimestamp(now - 60, UTC).isoformat(),
            "notAfter": datetime.fromtimestamp(now + 1800, UTC).isoformat(),
        },
        "rate": {"rps": 5, "concurrency": 2},
        "maxRuntimeSec": 300,
        "maxRequests": 100,
        "intrusive": False,
        "approvals": [OTHER, OTHER],
        "iat": int(now),
        "exp": int(now) + 600,
    }
    return {**claims, **change}
