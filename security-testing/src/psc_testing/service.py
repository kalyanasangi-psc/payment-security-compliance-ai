"""The testing service: takes one permitted job after the other and runs it in isolation.

It decides nothing: which test may run against what is in the signed job, and what a result is worth is
decided by Core and people. It has a certificate of its own, no database and no secret of a customer. It is
the only program that may use Docker.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import logging
import signal
import sys
import threading
import time
from collections.abc import Callable, Mapping
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any, Protocol
from urllib.parse import urlsplit
from uuid import UUID

from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import load_pem_public_key

from psc_testing import certificates
from psc_testing.containers import (
    BlockedError,
    Cell,
    Docker,
    StillThereError,
    StoppedError,
    gateway_template,
    new_enough,
    remove_all,
)
from psc_testing.core import Core, RefusedError, UnavailableError, client_context, upload
from psc_testing.jobs import (
    JOB_TYPE,
    TARGET_HOST,
    TARGET_PORT,
    Job,
    JobError,
    Seen,
    Signatures,
    Withdrawals,
    read_job,
)
from psc_testing.tools import TOOLS, Outcome, Target

_LOG = logging.getLogger(__name__)
FORMAT = "psc-security-test-1"
IDLE_SECONDS = 2.0
# More often than ADR-0012 asks for, so that a stop takes effect within ten seconds.
LIST_SECONDS = 3.0
ALIVE_SECONDS = 15.0
TRIES = 4
MEANING = (
    "Shows what this test saw at this time. No finding does not mean that a requirement is met. "
    "It replaces neither a scan by an approved vendor (ASV) nor a penetration test."
)

Upload = Callable[[Mapping[str, str], bytes], bool]


class CoreCalls(Protocol):
    def claim(self) -> tuple[UUID, UUID, str] | None: ...

    def withdrawn(self) -> str: ...

    def alive(self, job: UUID, lease: UUID) -> bool: ...

    def result(self, job: UUID, lease: UUID, body: Mapping[str, Any]) -> Mapping[str, str]: ...

    def failed(self, job: UUID, lease: UUID, reason: str) -> None: ...


Perform = Callable[[Job, Callable[[], bool]], tuple[Outcome, dict[str, Any]]]


class Runner:
    """Performs a job in containers against the practice website."""

    def __init__(
        self, docker: Docker, instance: str, inside_image: str, network: str, container: str, trusted: str
    ) -> None:
        self._docker = docker
        self._instance = instance
        self._inside = inside_image
        self._network = network
        self._container = container
        self._target = Target(TARGET_HOST, TARGET_PORT, trusted)

    def __call__(self, job: Job, may_go_on: Callable[[], bool]) -> tuple[Outcome, dict[str, Any]]:
        tool = TOOLS.get(job.tool)
        if tool is None:
            raise BlockedError("job_invalid")
        cell = Cell(self._docker, self._instance, job.id.hex[:12], self._network, self._container)
        try:
            address = cell.make(gateway_template(self._inside), tool.template(job.image))
            if not may_go_on():
                raise StoppedError
            pair = "".join(certificates.make(TARGET_HOST, timedelta(hours=2))) if tool.mode == "http" else ""
            cell.open(
                {
                    "mode": tool.mode,
                    "host": self._target.host,
                    "port": self._target.port,
                    "address": address,
                    "per_second": job.per_second,
                    "concurrent": job.concurrent,
                    "max_requests": job.max_requests,
                    "max_seconds": job.max_seconds,
                    "certificate": pair,
                }
            )
            seconds = min(float(job.max_seconds), job.ends - time.time())
            given = tool.given(self._target, max(1, int(seconds // 60)))
            raw = cell.tool(given, time.monotonic() + seconds, may_go_on)
            if raw is None:
                raise BlockedError("time_over")
            outcome, counts = tool.read(raw, self._target), cell.counts()
        finally:
            cell.remove()
        if outcome.version != job.tool_version:
            raise BlockedError("tool_failed")
        if counts["limitReached"]:
            raise BlockedError("limit_reached")
        if outcome.not_covered or counts["failed"]:
            raise BlockedError("not_complete")
        return outcome, counts


def document(
    job: Job, outcome: Outcome, counts: Mapping[str, Any], began: datetime, ended: datetime
) -> bytes:
    """The file that becomes evidence."""
    content = {
        "format": FORMAT,
        "test": job.test,
        "profile": job.profile,
        "tool": job.tool,
        "toolVersion": outcome.version,
        "image": job.image,
        "job": str(job.id),
        "plan": str(job.plan),
        "planDigest": job.plan_digest,
        "target": f"https://{TARGET_HOST}:{TARGET_PORT}",
        "practiceTarget": True,
        "startedAt": _utc(began),
        "endedAt": _utc(ended),
        "requests": counts["requests"],
        "refusedRequests": counts["refused"],
        "findings": outcome.findings,
        "withoutFinding": outcome.checks,
        "notCovered": list(TOOLS[job.tool].limits),
        "meaning": MEANING,
    }
    return json.dumps(content, ensure_ascii=False, indent=1).encode()


def _utc(moment: datetime) -> str:
    return moment.astimezone(UTC).replace(microsecond=0).isoformat().replace("+00:00", "Z")


class Service:
    def __init__(
        self,
        core: CoreCalls,
        signatures: Signatures,
        withdrawals: Withdrawals,
        seen: Seen,
        perform: Perform,
        send: Upload,
        pause: Callable[[float], object] | None = None,
    ) -> None:
        self._core = core
        self._signatures = signatures
        self._withdrawals = withdrawals
        self._seen = seen
        self._perform = perform
        self._send = send
        self._stop = threading.Event()
        self.broken = False
        self._pause = pause or self._stop.wait

    def stop(self) -> None:
        self._stop.set()

    def read_list(self) -> None:
        try:
            self._withdrawals.take(self._core.withdrawn())
        except (UnavailableError, RefusedError, JobError) as e:
            _LOG.warning("no list of withdrawn jobs: %s", type(e).__name__)

    def watch(self) -> None:
        while not self._stop.is_set():
            self.read_list()
            self._stop.wait(LIST_SECONDS)

    def work(self) -> bool:
        """One job; False if there was none, or none may start."""
        if not self._withdrawals.current():
            return False
        claimed = self._core.claim()
        if claimed is None:
            return False
        number, lease, signed = claimed
        # A list that was issued after the job was handed out: it knows of every earlier withdrawal.
        self.read_list()
        lost = threading.Event()
        over = threading.Event()
        heart = threading.Thread(target=self._stay, args=(number, lease, lost, over), daemon=True)
        heart.start()

        def may_go_on() -> bool:
            return not (lost.is_set() or self._stop.is_set()) and self._withdrawals.allows(number)

        try:
            said = self._run(number, lease, signed, may_go_on)
        except StoppedError:
            said = "stopped"
            self._end(number, lease, "stopped")
        except JobError as e:
            _LOG.error("job %s refused: %s", number, e)
            said = "job_invalid"
            self._end(number, lease, "job_invalid")
        except BlockedError as e:
            said = e.reason
            self._end(number, lease, e.reason)
        except StillThereError:
            _LOG.critical("job %s: its containers cannot be removed; this service ends", number)
            said = "isolation_failed"
            self.broken = True
            self.stop()
            self._end(number, lease, "isolation_failed")
        except RefusedError as e:
            said = f"refused: {e.code}"  # it ended meanwhile
        except Exception as e:  # noqa: BLE001 - one job must not end the program
            _LOG.error("job %s: %s", number, type(e).__name__)
            said = "internal_error"
            self._end(number, lease, "internal_error")
        finally:
            over.set()
        _LOG.info("job %s: %s", number, said)
        return True

    def _run(self, number: UUID, lease: UUID, signed: str, may_go_on: Callable[[], bool]) -> str:
        job = read_job(self._signatures.open(signed, JOB_TYPE), number, time.time())
        if not self._seen.first(number):
            raise JobError("repeated")
        if not may_go_on():
            raise StoppedError
        began = datetime.now(UTC)
        outcome, counts = self._perform(job, may_go_on)
        content = document(job, outcome, counts, began, datetime.now(UTC))
        if not may_go_on():
            raise StoppedError  # a stopped test hands in nothing
        body = {
            "sha256": hashlib.sha256(content).hexdigest(),
            "sizeBytes": len(content),
            "toolVersion": outcome.version,
            "requests": counts["requests"],
        }
        fields = self._again(lambda: self._core.result(number, lease, body))
        for attempt in range(TRIES):
            if self._send(fields, content):
                return "sent"
            self._pause(2.0**attempt)
        raise BlockedError("upload_failed")

    def _stay(self, job: UUID, lease: UUID, lost: threading.Event, over: threading.Event) -> None:
        """Tells Core that the job is still running, and learns whether it still may."""
        while not over.wait(ALIVE_SECONDS):
            try:
                if not self._core.alive(job, lease):
                    lost.set()
                    return
            except RefusedError:
                lost.set()
                return
            except UnavailableError:
                continue  # the list grows old by itself

    def _end(self, job: UUID, lease: UUID, reason: str) -> None:
        try:
            self._again(lambda: self._core.failed(job, lease, reason))
        except (RefusedError, UnavailableError):
            return  # it has ended, or ends when nobody reports for it

    def _again[T](self, call: Callable[[], T]) -> T:
        for attempt in range(TRIES - 1):
            try:
                return call()
            except UnavailableError:
                self._pause(2.0**attempt)
        return call()

    def run(self) -> None:
        threading.Thread(target=self.watch, daemon=True).start()
        while not self._stop.is_set():
            try:
                found = self.work()
            except (UnavailableError, RefusedError) as e:
                _LOG.warning("core: %s", type(e).__name__)
                found = False
            if not found:
                self._pause(IDLE_SECONDS)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Runs permitted security tests in isolation.")
    parser.add_argument("--profile", required=True)
    parser.add_argument("--instance", required=True, help="marks this program's containers")
    parser.add_argument(
        "--tls", type=Path, required=True, help="ca.pem, tester.pem, tester.key, test-jobs.pem"
    )
    parser.add_argument("--key-id", required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--inside-image", required=True)
    parser.add_argument("--practice-network", required=True)
    parser.add_argument("--practice-container", required=True)
    parser.add_argument("--practice-certificate", type=Path, required=True)
    parser.add_argument("--core-url", default="https://127.0.0.1:8082")
    parser.add_argument("--receiver-port", type=int, default=8085)
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stderr)
    if args.profile != "local":
        raise SystemExit("only the profile local is ready; isolation on AWS follows with M8")
    address = urlsplit(args.core_url)
    if address.scheme != "https" or address.hostname is None or address.port is None:
        raise SystemExit("--core-url is https://host:port")
    key = load_pem_public_key((args.tls / "test-jobs.pem").read_bytes())
    if not isinstance(key, ec.EllipticCurvePublicKey):
        raise SystemExit("test-jobs.pem is not a P-256 key")
    signatures = Signatures(args.key_id, key)
    docker = Docker()
    try:
        new_enough(docker)
    except BlockedError:
        raise SystemExit("Docker 28 or newer is needed: older ones cannot close a network") from None
    remove_all(docker, args.instance)
    seen = Seen(args.state / "seen")
    seen.forget_old(time.time())
    trusted = args.practice_certificate.read_text(encoding="ascii")
    service = Service(
        Core(address.hostname, address.port, client_context(args.tls)),
        signatures,
        Withdrawals(signatures),
        seen,
        Runner(
            docker,
            args.instance,
            args.inside_image,
            args.practice_network,
            args.practice_container,
            trusted,
        ),
        lambda fields, content: upload(args.receiver_port, fields, content),
    )
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: service.stop())
    _LOG.info("testing service ready")
    service.run()
    remove_all(docker, args.instance)
    if service.broken:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
