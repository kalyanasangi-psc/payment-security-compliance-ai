"""Signed jobs and the signed list of what was withdrawn (ADR-0012 §2 and §3).

Core signs with a key of its own; this service only has the public part. What limits a test is inside the
signature: the plan and its permission, the tool and its image, the address, the window and the numbers. A
job runs once, also after a restart of this program.
"""

from __future__ import annotations

import base64
import binascii
import json
import os
import re
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Any
from uuid import UUID

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature

ISSUER = "psc-authorization"
AUDIENCE = "psc-worker-manager:local"
JOB_TYPE = "psc-test-job+jws"
LIST_TYPE = "psc-test-withdrawals+jws"
# The only address that is ever tested. No setting adds another one (ADR-0022 amendment 1).
TARGET_HOST = "practice.psc.test"
TARGET_PORT = 8443
LONGEST = 60 * 60
CLOCK = 5.0  # seconds that the clocks may differ
STALE = 60.0
_IMAGE = re.compile(r"(?:ghcr\.io/zaproxy/zaproxy@)?sha256:[a-f0-9]{64}")
_WORD = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,99}")
_HASH = re.compile(r"[a-f0-9]{64}")


class JobError(Exception):
    """Not a job that may run. The text names the reason for the log and holds nothing of the job."""


@dataclass(frozen=True)
class Job:
    id: UUID
    test: str
    tool: str
    tool_version: str
    image: str
    profile: str
    plan: UUID
    plan_digest: str
    per_second: int
    concurrent: int
    max_requests: int
    max_seconds: int
    ends: float  # of the window or of the job, whichever is earlier


class Signatures:
    def __init__(self, key_id: str, key: ec.EllipticCurvePublicKey) -> None:
        if not isinstance(key.curve, ec.SECP256R1):
            raise ValueError("a P-256 key is needed")
        self._key_id = key_id
        self._key = key

    def open(self, text: str, kind: str) -> dict[str, Any]:
        """The claims, after the signature, the key, the kind and the two sides were checked."""
        if not isinstance(text, str) or len(text) > 100_000:
            raise JobError("form")
        parts = text.split(".")
        if len(parts) != 3:
            raise JobError("form")
        try:
            header = json.loads(_decode(parts[0]))
            signature = _decode(parts[2])
        except (ValueError, RecursionError):
            raise JobError("form") from None
        if header != {"alg": "ES256", "kid": self._key_id, "typ": kind} or len(signature) != 64:
            raise JobError("header")
        r, s = int.from_bytes(signature[:32], "big"), int.from_bytes(signature[32:], "big")
        try:
            self._key.verify(
                encode_dss_signature(r, s), f"{parts[0]}.{parts[1]}".encode(), ec.ECDSA(hashes.SHA256())
            )
        except (InvalidSignature, ValueError):
            raise JobError("signature") from None
        claims = json.loads(_decode(parts[1]))
        if not isinstance(claims, dict) or claims.get("iss") != ISSUER or claims.get("aud") != AUDIENCE:
            raise JobError("sides")
        return claims


def _decode(part: str) -> bytes:
    try:
        return base64.b64decode(part + "=" * (-len(part) % 4), altchars=b"-_", validate=True)
    except binascii.Error as e:
        raise ValueError("base64") from e


def _whole(value: object, low: int, high: int) -> int:
    if type(value) is not int or not low <= value <= high:
        raise JobError("numbers")
    return value


def _moment(value: object) -> float:
    if not isinstance(value, str):
        raise JobError("window")
    try:
        at = datetime.fromisoformat(value)
    except ValueError:
        raise JobError("window") from None
    if at.tzinfo is None:
        raise JobError("window")
    return at.timestamp()


def read_job(claims: dict[str, Any], expected: UUID, now: float) -> Job:
    """A job that may run now; anything unexpected in it and it does not."""
    try:
        if UUID(claims["jti"]) != expected or claims["intrusive"] is not False:
            raise JobError("job")
        # A credential would have to be handled; there is no test with one yet.
        if claims.get("credentialJwe") is not None:
            raise JobError("credential")
        (target,) = claims["targets"]
        UUID(target["proofId"])
        if (target["kind"], target["host"], target["ports"]) != ("l7_host", TARGET_HOST, [TARGET_PORT]):
            raise JobError("target")
        words = [claims["testId"], claims["toolId"], claims["toolVersion"], claims["profileId"]]
        if not all(isinstance(w, str) and _WORD.fullmatch(w) for w in words):
            raise JobError("names")
        image, digest = claims["imageDigest"], claims["planDigest"]
        if not _IMAGE.fullmatch(image) or not _HASH.fullmatch(digest):
            raise JobError("names")
        UUID(claims["authzRecordId"])
        begins, ends = _moment(claims["window"]["notBefore"]), _moment(claims["window"]["notAfter"])
        issued = _whole(claims["iat"], 0, 2**40)
        expires = _whole(claims["exp"], issued + 1, issued + LONGEST + 300)
        if now < begins - CLOCK or now < issued - CLOCK or now >= min(ends, expires):
            raise JobError("time")
        return Job(
            id=expected,
            test=words[0],
            tool=words[1],
            tool_version=words[2],
            image=image,
            profile=words[3],
            plan=UUID(claims["planId"]),
            plan_digest=digest,
            per_second=_whole(claims["rate"]["rps"], 1, 50),
            concurrent=_whole(claims["rate"]["concurrency"], 1, 10),
            max_requests=_whole(claims["maxRequests"], 1, 100_000),
            max_seconds=_whole(claims["maxRuntimeSec"], 1, LONGEST),
            ends=min(ends, float(expires)),
        )
    except (KeyError, TypeError, ValueError, AttributeError):
        raise JobError("form") from None


class Seen:
    """Which jobs ran, on disk. A file that is there already means: never again."""

    def __init__(self, folder: Path) -> None:
        self._folder = folder
        folder.mkdir(parents=True, exist_ok=True, mode=0o700)

    def first(self, job: UUID) -> bool:
        try:
            file = os.open(self._folder / str(job), os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        except FileExistsError:
            return False
        os.fsync(file)
        os.close(file)
        return True

    def forget_old(self, now: float) -> None:
        """A job is over long before a day is; after that its signature has expired anyway."""
        for file in self._folder.iterdir():
            if file.stat().st_mtime < now - 24 * 60 * 60:
                file.unlink(missing_ok=True)


class Withdrawals:
    """The latest list. Without one that is younger than a minute, nothing starts and nothing goes on."""

    def __init__(self, signatures: Signatures, clock: Callable[[], float] = time.time) -> None:
        self._signatures = signatures
        self._clock = clock
        self._lock = threading.Lock()
        self._issued = 0.0
        self._everything = True
        self._jobs: frozenset[str] = frozenset()

    def take(self, text: str) -> None:
        claims = self._signatures.open(text, LIST_TYPE)
        issued, jobs, everything = claims.get("iat"), claims.get("jobs"), claims.get("everything")
        if type(issued) is not int or type(everything) is not bool:
            raise JobError("list")
        if not isinstance(jobs, list) or not all(isinstance(j, str) for j in jobs):
            raise JobError("list")
        with self._lock:
            # An older list must not bring a withdrawn job back; nor may one from the future last longer.
            if issued < self._issued or issued > self._clock() + CLOCK:
                raise JobError("list")
            self._issued, self._everything = float(issued), everything
            self._jobs |= frozenset(jobs)  # once withdrawn, withdrawn for good

    def current(self) -> bool:
        with self._lock:
            return self._clock() - self._issued <= STALE and not self._everything

    def allows(self, job: UUID) -> bool:
        with self._lock:
            withdrawn = str(job) in self._jobs
        return self.current() and not withdrawn
