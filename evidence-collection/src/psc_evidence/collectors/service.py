"""The collector program (ADR-0023 amendment 2): takes one job after the other from Core.

It has a certificate of its own (``COLLECTOR``) and may only take a job, hand in its result and say that
it failed. It gets the credential of that one job and forgets it with the job. The file goes where every
upload goes, with the form Core signed for it, and through the same checks. Core decides what the file is
worth, whose it is and what it belongs to.
"""

from __future__ import annotations

import argparse
import hashlib
import http.client
import logging
import re
import secrets
import signal
import sys
import threading
from collections.abc import Callable, Mapping
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit
from uuid import UUID

from psc_evidence.collectors.base import VERSION, Assignment, Collected, Collector, collect
from psc_evidence.collectors.github import GitHub
from psc_evidence.collectors.jenkins import Jenkins
from psc_evidence.net.client import SourceError
from psc_evidence.pipeline.intake_client import _CoreClient, client_context
from psc_evidence.pipeline.ports import IntakeRefusedError, IntakeUnavailableError

_LOG = logging.getLogger(__name__)
IDLE_SECONDS = 3.0
TRIES = 4
PRACTICE = re.compile(r"http://127\.0\.0\.1:[0-9]{2,5}")
COLLECTORS: Mapping[str, Collector] = {c.provider: c for c in (GitHub(), Jenkins())}

Upload = Callable[[Mapping[str, str], bytes], bool]


class CoreJobs(_CoreClient):
    """The collector's four calls."""

    def claim(self) -> tuple[UUID, UUID, Assignment] | None:
        answer = self._send("/internal/collections/claim", {})
        if answer.get("jobId") is None:
            return None
        try:
            job, lease, a = UUID(answer["jobId"]), UUID(answer["lease"]), answer["assignment"]
            values = [a["provider"], a["baseUrl"], a["resource"], a["credential"]]
            capability = a["capability"]
            if not all(isinstance(v, str) for v in values) or not isinstance(capability, str | None):
                raise TypeError
        except (KeyError, TypeError, ValueError, AttributeError):
            raise IntakeUnavailableError("core answer malformed") from None
        return job, lease, Assignment(values[0], values[1], values[2], capability, values[3])

    def result(self, job: UUID, lease: UUID, collected: Collected) -> Mapping[str, str] | None:
        """The form for the file, or None if Core does not want it."""
        body = {
            "sha256": hashlib.sha256(collected.content).hexdigest(),
            "sizeBytes": len(collected.content),
            "notRead": collected.not_read,
            "collectorVersion": VERSION,
        }
        fields = self._report(job, "result", lease, body).get("fields")
        if fields is None:
            return None
        if not isinstance(fields, dict) or not all(isinstance(v, str) for v in fields.values()):
            raise IntakeUnavailableError("core answer malformed")
        return fields

    def checked(self, job: UUID, lease: UUID) -> None:
        self._report(job, "checked", lease, {"collectorVersion": VERSION})

    def failed(self, job: UUID, lease: UUID, reason: str) -> None:
        self._report(job, "failed", lease, {"reason": reason})

    def _report(self, job: UUID, step: str, lease: UUID, body: dict[str, Any]) -> dict[str, Any]:
        return self._send(f"/internal/collections/{job}/{step}", {**body, "lease": str(lease)})


def form(fields: Mapping[str, str], content: bytes) -> tuple[str, bytes]:
    """The form with the file last, as for S3."""
    boundary = secrets.token_hex(16)
    body = bytearray()
    for name, value in fields.items():
        if re.search(r'[\r\n"]', name) or re.search(r"[\r\n]", value):
            raise ValueError("form field")
        body += f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode()
    body += f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="file"\r\n'.encode()
    body += b"Content-Type: application/json\r\n\r\n" + content + f"\r\n--{boundary}--\r\n".encode()
    return f"multipart/form-data; boundary={boundary}", bytes(body)


def local_upload(port: int) -> Upload:
    """Posts to the receiver of ``make local`` on this machine."""

    def upload(fields: Mapping[str, str], content: bytes) -> bool:
        kind, body = form(fields, content)
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        try:
            connection.request("POST", "/local-upload", body=body, headers={"Content-Type": kind})
            status = connection.getresponse().status
        except (OSError, http.client.HTTPException):
            return False
        finally:
            connection.close()
        return status in (204, 409)  # 409: it arrived before

    return upload


class Service:
    def __init__(
        self,
        core: CoreJobs,
        upload: Upload,
        practice: frozenset[str] = frozenset(),
        collectors: Mapping[str, Collector] = COLLECTORS,
        pause: Callable[[float], object] | None = None,
    ) -> None:
        self._core = core
        self._upload = upload
        self._practice = practice
        self._collectors = collectors
        self._stop = threading.Event()
        self._pause = pause or self._stop.wait

    def stop(self) -> None:
        self._stop.set()

    def work(self) -> bool:
        """One job; False if there was none."""
        claimed = self._core.claim()
        if claimed is None:
            return False
        job, lease, assignment = claimed
        try:
            outcome = self._run(job, lease, assignment)
        except SourceError as e:
            outcome = reason = e.reason
            self._again(lambda: self._core.failed(job, lease, reason))
        except IntakeRefusedError as e:
            outcome = f"refused: {e.code}"  # ended meanwhile, for example with the connection
        except Exception as e:  # noqa: BLE001 - one job must not end the program
            # Only the kind: a message could quote a request with its credential.
            _LOG.error("job %s: %s", job, type(e).__name__)
            outcome = "internal_error"
            self._again(lambda: self._core.failed(job, lease, "internal_error"))
        _LOG.info("job %s %s %s: %s", job, assignment.provider, assignment.capability or "check", outcome)
        return True

    def _run(self, job: UUID, lease: UUID, assignment: Assignment) -> str:
        collector = self._collectors.get(assignment.provider)
        if collector is None:
            raise SourceError("internal_error")
        collected = collect(collector, assignment, self._practice)
        if collected is None:
            self._again(lambda: self._core.checked(job, lease))
            return "checked"
        fields = self._again(lambda: self._core.result(job, lease, collected))
        if fields is None:
            return "nothing to send"
        for attempt in range(TRIES):
            if self._upload(fields, collected.content):
                return "sent"
            self._pause(2.0**attempt)
        raise SourceError("upload_failed")

    def _again[T](self, call: Callable[[], T]) -> T:
        """Core restarting for a moment must not cost a job; every report can be repeated."""
        for attempt in range(TRIES - 1):
            try:
                return call()
            except IntakeUnavailableError:
                self._pause(2.0**attempt)
        return call()

    def run(self) -> None:
        while not self._stop.is_set():
            try:
                found = self.work()
            except (IntakeUnavailableError, IntakeRefusedError) as e:
                _LOG.warning("core: %s", e)
                found = False
            if not found:
                self._pause(IDLE_SECONDS)


def practice_addresses(profile: str, addresses: list[str]) -> frozenset[str]:
    """Practice servers are for development; anywhere else the program does not start with one."""
    if addresses and profile not in ("local", "test"):
        raise SystemExit("practice servers need the profile local or test")
    if not all(PRACTICE.fullmatch(a) for a in addresses):
        raise SystemExit("a practice server is http://127.0.0.1:<port>")
    return frozenset(addresses)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Collects evidence from connected systems.")
    parser.add_argument("--profile", required=True)
    parser.add_argument("--tls", type=Path, required=True, help="ca.pem, collector.pem and collector.key")
    parser.add_argument("--core-url", default="https://127.0.0.1:8082")
    parser.add_argument("--receiver-port", type=int, default=8085)
    parser.add_argument("--practice", action="append", default=[], help="address of a practice server")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stderr)
    practice = practice_addresses(args.profile, args.practice)
    if args.profile != "local":
        raise SystemExit("only the profile local is ready; the deployed collector follows with M8")
    core = urlsplit(args.core_url)
    if core.scheme != "https" or core.hostname is None or core.port is None:
        raise SystemExit("--core-url is https://host:port")
    context = client_context(args.tls / "ca.pem", args.tls / "collector.pem", args.tls / "collector.key")
    service = Service(CoreJobs(core.hostname, core.port, context), local_upload(args.receiver_port), practice)
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: service.stop())
    _LOG.info("collector ready")
    service.run()


if __name__ == "__main__":
    main()
