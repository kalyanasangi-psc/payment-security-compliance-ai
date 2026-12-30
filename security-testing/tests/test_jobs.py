from __future__ import annotations

import base64
import json
import time
import uuid
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import pytest
from signing import JOB, Signer, job_claims

from psc_testing.jobs import (
    JOB_TYPE,
    LIST_TYPE,
    STALE,
    JobError,
    Seen,
    Withdrawals,
    read_job,
)


def test_a_signed_job_is_read(signer: Signer) -> None:
    job = read_job(signer.signatures.open(signer.sign(job_claims()), JOB_TYPE), JOB, time.time())
    assert (job.id, job.tool, job.max_requests) == (JOB, "psc-web-check", 100)


def test_a_changed_or_foreign_job_is_refused(signer: Signer) -> None:
    good = signer.sign(job_claims())
    header, claims, signature = good.split(".")
    more = json.loads(base64.urlsafe_b64decode(claims + "=="))
    more["maxRequests"] = 99999
    changed = base64.urlsafe_b64encode(json.dumps(more).encode()).decode().rstrip("=")
    none = base64.urlsafe_b64encode(b'{"alg":"none"}').decode().rstrip("=")
    bad = [
        f"{header}.{changed}.{signature}",
        f"{none}.{claims}.",
        f"{header}.{claims}.",
        f"{header}.{claims}",
        "",
        Signer().sign(job_claims()),  # another key under the same name
        signer.sign(job_claims(), kid="other"),
        signer.sign(job_claims(), kind=LIST_TYPE),
        signer.sign(job_claims(aud="psc-worker-manager:other")),
        signer.sign(job_claims(iss="somebody")),
    ]
    for text in bad:
        with pytest.raises(JobError):
            signer.signatures.open(text, JOB_TYPE)


def iso(offset: float) -> str:
    return datetime.fromtimestamp(time.time() + offset, UTC).isoformat()


@pytest.mark.parametrize(
    "change",
    [
        {"jti": str(uuid.uuid4())},
        {"intrusive": True},
        {"credentialJwe": "secret"},
        {"targets": []},
        {"targets": [{**job_claims()["targets"][0], "host": "example.com"}]},
        {"targets": [{**job_claims()["targets"][0], "ports": [22]}]},
        {"targets": [{**job_claims()["targets"][0], "ports": [8443, 22]}]},
        {"targets": [{**job_claims()["targets"][0], "kind": "ip"}]},
        {"targets": job_claims()["targets"] * 2},
        {"imageDigest": "alpine:latest"},
        {"imageDigest": "docker.io/evil@sha256:" + "a" * 64},
        {"toolId": "--privileged"},
        {"planDigest": "x"},
        {"maxRequests": 0},
        {"maxRequests": True},
        {"maxRuntimeSec": 7200},
        {"rate": {"rps": 1000, "concurrency": 1}},
        {"window": {"notBefore": iso(60), "notAfter": iso(600)}},
        {"window": {"notBefore": iso(-600), "notAfter": iso(-1)}},
        {"window": {"notBefore": "2026-01-01T00:00:00", "notAfter": iso(600)}},
        {"iat": int(time.time()) + 600, "exp": int(time.time()) + 1200},
        {"exp": int(time.time()) - 1},
        {"exp": int(time.time()) + 90_000},
    ],
)
def test_a_job_outside_its_limits_is_refused(change: dict[str, Any]) -> None:
    with pytest.raises(JobError):
        read_job(job_claims(**change), JOB, time.time())


def test_a_missing_part_is_refused() -> None:
    for name in set(job_claims()) - {"tenant", "assessmentVersionId", "authzDocSha256", "approvals", "sub"}:
        claims = job_claims()
        del claims[name]
        if name in ("iss", "aud"):
            continue  # looked at with the signature
        with pytest.raises(JobError):
            read_job(claims, JOB, time.time())


def test_a_job_runs_once_also_after_a_restart(tmp_path: Path) -> None:
    assert Seen(tmp_path / "seen").first(JOB)
    again = Seen(tmp_path / "seen")
    again.forget_old(time.time())
    assert not again.first(JOB)


@pytest.fixture
def clock() -> list[float]:
    return [time.time()]


def test_nothing_runs_without_a_young_list(signer: Signer, clock: list[float]) -> None:
    lists = Withdrawals(signer.signatures, lambda: clock[0])
    assert not lists.current() and not lists.allows(JOB)
    lists.take(signer.list(clock[0]))
    assert lists.allows(JOB)
    clock[0] += STALE + 1.5
    assert not lists.current() and not lists.allows(JOB)


def test_a_withdrawn_job_stays_withdrawn(signer: Signer, clock: list[float]) -> None:
    lists = Withdrawals(signer.signatures, lambda: clock[0])
    old = signer.list(clock[0] - 10)
    lists.take(signer.list(clock[0], jobs=[str(JOB)]))
    assert lists.current() and not lists.allows(JOB)
    with pytest.raises(JobError):
        lists.take(old)
    assert not lists.allows(JOB)


def test_everything_can_be_switched_off(signer: Signer, clock: list[float]) -> None:
    lists = Withdrawals(signer.signatures, lambda: clock[0])
    lists.take(signer.list(clock[0], everything=True))
    assert not lists.current()


def test_a_wrong_list_is_no_list(signer: Signer, clock: list[float]) -> None:
    lists = Withdrawals(signer.signatures, lambda: clock[0])
    makers: list[Callable[[], str]] = [
        lambda: signer.list(clock[0] + 3600),
        lambda: signer.sign(job_claims()),
        lambda: Signer().list(clock[0]),
        lambda: signer.sign({**signer.list_claims(clock[0]), "jobs": "all"}, kind=LIST_TYPE),
        lambda: signer.sign({**signer.list_claims(clock[0]), "everything": None}, kind=LIST_TYPE),
    ]
    for make in makers:
        with pytest.raises(JobError):
            lists.take(make())
    assert not lists.current()
