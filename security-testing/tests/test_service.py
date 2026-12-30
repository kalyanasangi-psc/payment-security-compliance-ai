from __future__ import annotations

import json
import threading
import time
from collections.abc import Callable, Mapping
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

from signing import JOB, Signer, job_claims

from psc_testing import service
from psc_testing.containers import BlockedError, StillThereError, StoppedError
from psc_testing.core import RefusedError, UnavailableError
from psc_testing.jobs import Job, Seen, Withdrawals
from psc_testing.service import Service
from psc_testing.tools import Outcome

FINDING = {"rule": "psc-header-csp", "severity": "medium", "title": "Missing", "place": "/"}


class FakeCore:
    def __init__(self, signer: Signer, claims: dict[str, Any] | None = None) -> None:
        self.signer = signer
        self.job: str | None = signer.sign(claims or job_claims())
        self.jobs: list[str] = []
        self.lists = True
        self.ended = False
        self.may = True
        self.reports: list[tuple[str, Any]] = []
        self.unavailable = 0

    def claim(self) -> tuple[UUID, UUID, str] | None:
        job, self.job = self.job, None
        return (JOB, uuid4(), job) if job else None

    def withdrawn(self) -> str:
        if not self.lists:
            raise UnavailableError
        return self.signer.list(time.time(), self.jobs)

    def alive(self, job: UUID, lease: UUID) -> bool:
        if self.ended:
            raise RefusedError("UNKNOWN_JOB")
        return self.may

    def result(self, job: UUID, lease: UUID, body: Mapping[str, Any]) -> Mapping[str, str]:
        if self.unavailable:
            self.unavailable -= 1
            raise UnavailableError
        self.reports.append(("result", body))
        return {"key": "x"}

    def failed(self, job: UUID, lease: UUID, reason: str) -> None:
        self.reports.append(("failed", reason))


Work = Callable[[Job, Callable[[], bool]], tuple[Outcome, dict[str, Any]]]


def done(_job: Job, _may: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
    return Outcome("psc-web-check-1.0.0", [FINDING], ["psc-tls-13"], []), {"requests": 9, "refused": 0}


def until_stopped(_job: Job, may_go_on: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
    for _ in range(500):
        if not may_go_on():
            raise StoppedError
        time.sleep(0.01)
    raise AssertionError("not stopped")


def make(core: FakeCore, tmp_path: Path, perform: Work = done) -> tuple[Service, list[bytes]]:
    sent: list[bytes] = []

    def send(fields: Mapping[str, str], content: bytes) -> bool:
        sent.append(content)
        return True

    lists = Withdrawals(core.signer.signatures)
    made = Service(
        core, core.signer.signatures, lists, Seen(tmp_path / "s"), perform, send, pause=lambda _: None
    )
    made.read_list()
    return made, sent


def test_a_result_says_what_was_done(signer: Signer, tmp_path: Path) -> None:
    core = FakeCore(signer)
    core.unavailable = 2
    made, sent = make(core, tmp_path)
    assert made.work()
    content = json.loads(sent[0])
    assert content["format"] == "psc-security-test-1" and content["findings"] == [FINDING]
    assert content["requests"] == 9 and content["notCovered"] and "penetration test" in content["meaning"]
    assert [r[0] for r in core.reports] == ["result"]
    assert not made.work()


def test_without_a_list_no_job_is_taken(signer: Signer, tmp_path: Path) -> None:
    core = FakeCore(signer)
    core.lists = False
    made, sent = make(core, tmp_path)
    assert not made.work()
    assert core.job is not None and sent == []


def test_a_job_withdrawn_before_it_starts_does_not_run(signer: Signer, tmp_path: Path) -> None:
    core = FakeCore(signer)

    def never(_job: Job, _may: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
        raise AssertionError("it ran")

    made, sent = make(core, tmp_path, never)
    core.jobs = [str(JOB)]
    assert made.work()
    assert core.reports == [("failed", "stopped")] and sent == []


def test_a_withdrawal_stops_a_running_test(signer: Signer, tmp_path: Path) -> None:
    core = FakeCore(signer)
    made, sent = make(core, tmp_path, until_stopped)

    def withdraw() -> None:
        core.jobs = [str(JOB)]
        made.read_list()

    threading.Timer(0.1, withdraw).start()
    assert made.work()
    assert core.reports == [("failed", "stopped")] and sent == []


def test_a_test_stops_when_core_no_longer_knows_it(
    signer: Signer,
    tmp_path: Path,
    monkeypatch: Any,  # noqa: ANN401
) -> None:
    monkeypatch.setattr(service, "ALIVE_SECONDS", 0.05)
    core = FakeCore(signer)
    core.ended = True
    made, sent = make(core, tmp_path, until_stopped)
    assert made.work()
    assert core.reports == [("failed", "stopped")] and sent == []


def test_a_test_stops_when_core_says_that_it_ended(
    signer: Signer,
    tmp_path: Path,
    monkeypatch: Any,  # noqa: ANN401
) -> None:
    monkeypatch.setattr(service, "ALIVE_SECONDS", 0.05)
    core = FakeCore(signer)
    core.may = False
    made, sent = make(core, tmp_path, until_stopped)
    assert made.work()
    assert core.reports == [("failed", "stopped")] and sent == []


def test_a_container_that_stays_ends_the_service(signer: Signer, tmp_path: Path) -> None:
    def stays(_job: Job, _may: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
        raise StillThereError

    core = FakeCore(signer)
    made, sent = make(core, tmp_path, stays)
    assert made.work() and made.broken and sent == []
    made.run()  # returns at once instead of taking another job


def test_a_stop_after_the_last_request_still_counts(signer: Signer, tmp_path: Path) -> None:
    core = FakeCore(signer)

    def stopped_at_the_end(job: Job, may: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
        core.jobs = [str(JOB)]
        made.read_list()
        return done(job, may)

    made, sent = make(core, tmp_path, stopped_at_the_end)
    assert made.work()
    assert core.reports == [("failed", "stopped")] and sent == []


def test_a_forged_and_a_repeated_job_are_refused(signer: Signer, tmp_path: Path) -> None:
    core = FakeCore(signer)
    core.job = Signer().sign(job_claims())
    made, sent = make(core, tmp_path)
    assert made.work()
    core.job = signer.sign(job_claims())
    assert made.work()
    core.job = signer.sign(job_claims())
    assert made.work()
    assert [r if r[0] == "failed" else r[0] for r in core.reports] == [
        ("failed", "job_invalid"),
        "result",
        ("failed", "job_invalid"),
    ]
    assert len(sent) == 1


def test_what_blocks_a_test_is_reported(signer: Signer, tmp_path: Path) -> None:
    def blocked(_job: Job, _may: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
        raise BlockedError("isolation_mismatch")

    core = FakeCore(signer)
    made, _ = make(core, tmp_path, blocked)
    assert made.work()
    assert core.reports == [("failed", "isolation_mismatch")]


def test_an_error_of_ours_names_no_content(signer: Signer, tmp_path: Path) -> None:
    def broken(_job: Job, _may: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
        raise ValueError("something of the website")

    core = FakeCore(signer)
    made, _ = make(core, tmp_path, broken)
    assert made.work()
    assert core.reports == [("failed", "internal_error")]
