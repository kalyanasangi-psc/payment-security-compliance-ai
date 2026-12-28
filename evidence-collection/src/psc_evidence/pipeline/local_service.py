"""The evidence service of ``make local``: receives uploads and runs every stage in one program.

Development only, with synthetic files. It listens on 127.0.0.1 and stands in for the quarantine
bucket: it takes the form a browser would send to S3, and only one that Core signed
(``LocalUploadTarget``, HMAC with a key of this machine). The stages are the real ones and report to
Core over mutual TLS with one certificate each. On AWS each stage is a program of its own
(:mod:`psc_evidence.pipeline.worker`) and every file is parsed in its own isolated task; the child
process that parses here is not such a boundary.
"""

from __future__ import annotations

import argparse
import contextlib
import hashlib
import hmac
import json
import logging
import os
import re
import shutil
import signal
import sys
import threading
import time
from collections.abc import Mapping
from dataclasses import asdict, dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit
from uuid import UUID

from psc_evidence.pipeline.clamav import ClamdScanner
from psc_evidence.pipeline.intake_client import HttpsCoreCleanups, HttpsCoreIntake, client_context
from psc_evidence.pipeline.limits import SCAN_MAX_BYTES
from psc_evidence.pipeline.local import LocalObjectStore
from psc_evidence.pipeline.ports import (
    CoreCleanups,
    InvalidKeyError,
    Message,
    ObjectExistsError,
    ObjectNotFoundError,
    Stage,
    StageIntakes,
    StoreUnavailableError,
)
from psc_evidence.pipeline.stages import (
    STAGES,
    KeepMessageError,
    Pipeline,
    PipelineConfig,
    message_for,
    submit,
)
from psc_evidence.pipeline.sweep import sweep

_LOG = logging.getLogger(__name__)

HOST = "127.0.0.1"
PATH = "/local-upload"
SIGNED = ("key", "Content-Type", "x-psc-content-length-range", "x-psc-expires")
SIGNATURE = "x-psc-signature"
FORM_OVERHEAD = 16 * 1024  # everything of the form but the file
SWEEP_SECONDS = 600.0
RETRY_SECONDS = 5.0
BODY_SECONDS = 60.0  # to send a whole form
BUSY_SECONDS = 10.0  # to wait for the form before it
RECEIPT_SECONDS = 24 * 3600.0  # far longer than Core's forms are valid
_BOUNDARY = re.compile(r'^multipart/form-data; *boundary="?([A-Za-z0-9\'()+_,./:=?-]{1,70})"?$')
_FIELD = re.compile(
    rb'^Content-Disposition: form-data; name="([^"\r\n]{1,64})"(; filename="[^\r\n]*")?$', re.I
)


class RefusedError(Exception):
    """The upload is not taken. ``status`` and ``code`` as S3 answers them."""

    def __init__(self, status: int, code: str) -> None:
        super().__init__(code)
        self.status = status
        self.code = code


# ---------- The form ----------


def read_form(content_type: str, body: bytes) -> tuple[dict[str, str], bytes]:
    """The fields and the file of a form as browsers send it; the file must come last, as for S3."""
    match = _BOUNDARY.match(content_type)
    if match is None:
        raise RefusedError(400, "MalformedPOSTRequest")
    mark = b"--" + match[1].encode("ascii")
    fields: dict[str, str] = {}
    position = 0
    while body.startswith(mark + b"\r\n", position):
        start = position + len(mark) + 2
        end = body.find(b"\r\n\r\n", start, start + FORM_OVERHEAD)
        if end < 0:
            break
        named = [m for line in body[start:end].split(b"\r\n") if (m := _FIELD.match(line))]
        if len(named) != 1:
            break
        name = named[0][1].decode("utf-8", "replace")
        if name == "file":
            tail = b"\r\n" + mark + b"--"
            stop = body.find(b"\r\n" + mark, end + 4)
            if stop < 0 or body[stop:].rstrip(b"\r\n") != tail:
                break
            return fields, body[end + 4 : stop]
        stop = body.find(b"\r\n" + mark, end + 4, end + 4 + FORM_OVERHEAD)
        if stop < 0 or name in fields:
            break
        fields[name] = body[end + 4 : stop].decode("utf-8", "replace")
        position = stop + 2
    raise RefusedError(400, "MalformedPOSTRequest")


def signature(secret: bytes, fields: Mapping[str, str]) -> str:
    text = "\n".join(["psc-local-upload-v1", *(fields[name] for name in SIGNED)])
    return hmac.new(secret, text.encode("utf-8"), hashlib.sha256).hexdigest()


def check_form(secret: bytes, fields: Mapping[str, str], size: int, now: float) -> None:
    """Core signed exactly these fields, not too long ago, and the file is as large as declared."""
    if set(fields) != {*SIGNED, SIGNATURE}:
        raise RefusedError(403, "AccessDenied")
    given = fields[SIGNATURE].encode("utf-8")
    if not hmac.compare_digest(signature(secret, fields).encode("ascii"), given):
        raise RefusedError(403, "SignatureDoesNotMatch")
    if now >= int(fields["x-psc-expires"]):
        raise RefusedError(403, "AccessDenied")
    least, _, most = fields["x-psc-content-length-range"].partition(",")
    if size < int(least):
        raise RefusedError(400, "EntityTooSmall")
    if size > int(most):
        raise RefusedError(400, "EntityTooLarge")


# ---------- The queue ----------


class DirectoryQueue:
    """The stage queue as files, so that a restart continues where the last run stopped. A message
    stays until its stage is done with it (at-least-once delivery, as SQS)."""

    def __init__(self, root: Path) -> None:
        self._root = root
        self._changed = threading.Event()
        for stage in Stage:
            (root / stage.value).mkdir(parents=True, exist_ok=True, mode=0o700)

    def _path(self, stage: Stage, upload_id: UUID) -> Path:
        return self._root / stage.value / f"{upload_id}.json"

    def send(self, stage: Stage, message: Message) -> None:
        path = self._path(stage, message.upload_id)
        temporary = path.with_suffix(".tmp")
        temporary.write_text(json.dumps(asdict(message), default=str), encoding="utf-8")
        os.replace(temporary, path)
        self._changed.set()

    def dead_letter(self, stage: Stage, message: Message, reason: str) -> None:
        _LOG.error("ALERT %s: upload %s given up: %s", stage.value, message.upload_id, reason)

    def waiting(self) -> list[tuple[Stage, Message]]:
        found: list[tuple[Stage, Message]] = []
        for stage in Stage:
            files = sorted((self._root / stage.value).glob("*.json"), key=lambda p: p.stat().st_mtime)
            for path in files:
                found.append((stage, self._read(path)))
        return found

    def current(self, stage: Stage, upload_id: UUID) -> Message | None:
        """The message as it is now: an earlier stage that ran again may have replaced it."""
        try:
            return self._read(self._path(stage, upload_id))
        except FileNotFoundError:
            return None

    @staticmethod
    def _read(path: Path) -> Message:
        values = json.loads(path.read_text(encoding="utf-8"))
        values["upload_id"] = UUID(values["upload_id"])
        return Message(**values)

    def done(self, stage: Stage, message: Message) -> None:
        self._path(stage, message.upload_id).unlink(missing_ok=True)

    def wait(self, seconds: float) -> None:
        self._changed.wait(seconds)
        self._changed.clear()


# ---------- The service ----------


@dataclass
class LocalService:
    pipeline: Pipeline
    queue: DirectoryQueue
    quarantine: LocalObjectStore
    intermediate: LocalObjectStore
    cleanups: CoreCleanups
    secret: bytes
    received: Path  # one empty file per upload received

    def receive(self, content_type: str, body: bytes) -> UUID:
        """Stores a file Core signed the form of, once, and starts the scan."""
        fields, data = read_form(content_type, body)
        check_form(self.secret, fields, len(data), time.time())
        key = fields["key"]
        try:
            message = message_for(key)
            receipt = self.received / str(message.upload_id)
            # The object itself is gone once its checks are done, but the form may still be valid.
            if receipt.exists():
                raise ObjectExistsError(key)
            self.quarantine.put_new(key, data, fields["Content-Type"])
            receipt.touch()
            submit(self.pipeline, message.upload_id, key)
        except (InvalidKeyError, ValueError):
            raise RefusedError(403, "AccessDenied") from None
        except ObjectExistsError:
            raise RefusedError(409, "AlreadyUploaded") from None
        except (StoreUnavailableError, OSError):
            # Nothing stays behind, so that the same form can be sent again.
            _LOG.exception("upload %s could not be stored", message.upload_id)
            with contextlib.suppress(StoreUnavailableError, OSError):
                self.quarantine.delete(key)
                receipt.unlink(missing_ok=True)
            raise RefusedError(503, "ServiceUnavailable") from None
        _LOG.info("upload %s received (%d bytes)", message.upload_id, len(data))
        return message.upload_id

    def resume(self) -> int:
        """Starts files that were stored but never queued; the queued ones continue by themselves."""
        queued = {message.upload_id for _, message in self.queue.waiting()}
        started = 0
        for key in self.quarantine.keys():
            try:
                message = message_for(key)
            except (InvalidKeyError, ValueError):
                continue
            try:
                self.quarantine.head(key)
            except ObjectNotFoundError:
                self.quarantine.delete(key)  # without its type: the form can be sent again
                continue
            (self.received / str(message.upload_id)).touch()
            if message.upload_id not in queued:
                submit(self.pipeline, message.upload_id, key)
                started += 1
        return started

    def work(self) -> bool:
        """Every waiting message once; False if one has to be tried again later."""
        kept = False
        for stage, listed in self.queue.waiting():
            message = self.queue.current(stage, listed.upload_id)
            if message is None:
                continue
            try:
                outcome = STAGES[stage](self.pipeline, message)
            except KeepMessageError as e:
                _LOG.warning("%s: upload %s waits: %s", stage.value, message.upload_id, e)
                kept = True
                continue
            if outcome.status != "forwarded":
                self._forget_intermediates(message.upload_id)
            self.queue.done(stage, message)
            _LOG.info(
                "%s: upload %s %s %s", stage.value, outcome.upload_id, outcome.status, outcome.reason or ""
            )
        return not kept

    def _forget_intermediates(self, upload_id: UUID) -> None:
        """A parse that ran twice around a restart left two outputs; the DLP stage knows one."""
        for key in self.intermediate.keys():
            if key.split("/")[1:2] == [str(upload_id)]:
                self.intermediate.delete(key)

    def clean_start(self) -> None:
        """Removes what a stopped run left half done: parser folders and unfinished writes. Before
        the receiver starts."""
        if (root := self.pipeline.config.work_root) is not None:
            shutil.rmtree(root, ignore_errors=True)
        for store in (self.quarantine, self.intermediate, self.pipeline.evidence):
            if isinstance(store, LocalObjectStore):
                store.discard_unfinished()

    def forget_receipts(self) -> None:
        for receipt in self.received.iterdir():
            if time.time() - receipt.stat().st_mtime > RECEIPT_SECONDS:
                receipt.unlink()

    def run(self) -> None:
        swept = float("-inf")
        while True:
            if time.monotonic() - swept >= SWEEP_SECONDS:
                sweep(self.quarantine, self.intermediate, self.cleanups)
                self.forget_receipts()
                swept = time.monotonic()
            if not self.work():
                time.sleep(RETRY_SECONDS)
            elif not self.queue.waiting():
                self.queue.wait(SWEEP_SECONDS)


def server(
    service: LocalService,
    port: int,
    origin: str,
    body_seconds: float = BODY_SECONDS,
    busy_seconds: float = BUSY_SECONDS,
) -> ThreadingHTTPServer:
    """The receiver, always on the loopback address."""
    one_at_a_time = threading.Lock()  # a form is held in memory

    class Handler(BaseHTTPRequestHandler):
        timeout = body_seconds
        server_version = "psc-local-upload"
        sys_version = ""

        def do_GET(self) -> None:  # noqa: N802 - the name http.server calls
            self._answer(200 if self.path == "/health" else 404, "")

        def do_POST(self) -> None:  # noqa: N802
            # Whatever is not read of a refused form must not be taken for the next request.
            self.close_connection = True
            try:
                if self.path != PATH:
                    raise RefusedError(404, "NotFound")
                if self.headers.get("Origin", origin) != origin:
                    raise RefusedError(403, "AccessDenied")  # another web page on this machine
                length = self.headers.get("Content-Length", "")
                if not re.fullmatch(r"\d{1,12}", length):
                    raise RefusedError(411, "MissingContentLength")
                if int(length) > SCAN_MAX_BYTES + FORM_OVERHEAD:
                    raise RefusedError(400, "EntityTooLarge")
                if not one_at_a_time.acquire(timeout=busy_seconds):
                    raise RefusedError(503, "SlowDown")
                try:
                    service.receive(self.headers.get("Content-Type", ""), self._body(int(length)))
                finally:
                    one_at_a_time.release()
                self._answer(204, "")
            except RefusedError as e:
                _LOG.warning("upload refused: %s", e.code)
                self._answer(e.status, e.code)
            except TimeoutError:
                self._answer(408, "RequestTimeout")

        def _body(self, length: int) -> bytes:
            """The whole form within the time limit, however slowly it is sent."""
            end = time.monotonic() + body_seconds
            body = bytearray()
            while len(body) < length:
                self.connection.settimeout(max(end - time.monotonic(), 0.001))
                part = self.rfile.read1(min(length - len(body), 1 << 20))
                if not part:
                    raise RefusedError(400, "IncompleteBody")
                body += part
                if time.monotonic() > end:
                    raise TimeoutError
            return bytes(body)

        def _answer(self, status: int, code: str) -> None:
            body = code.encode("ascii")
            with contextlib.suppress(ConnectionError):
                self.send_response(status)
                self.send_header("Content-Type", "text/plain")
                if status != 204:
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        def log_message(self, format: str, *args: object) -> None:  # noqa: A002
            """The outcome is logged above; request lines are not."""

    return ThreadingHTTPServer((HOST, port), Handler)


# ---------- Start ----------


def _arguments(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="The evidence service of `make local`.")
    parser.add_argument("--state", type=Path, required=True, help="folder of the stored files and the queue")
    parser.add_argument("--tls", type=Path, required=True, help="ca.pem and NAME.pem, NAME.key per identity")
    parser.add_argument("--upload-key", type=Path, required=True, help="the key Core signs forms with")
    parser.add_argument("--core-url", default=f"https://{HOST}:8082")
    parser.add_argument("--clamd", default=f"{HOST}:3310")
    parser.add_argument("--port", type=int, default=8085)
    parser.add_argument("--origin", default="http://localhost:5173", help="the portal's address")
    return parser.parse_args(argv)


def build(args: argparse.Namespace) -> LocalService:
    core = urlsplit(args.core_url)
    if core.scheme != "https" or core.hostname != HOST or not core.port:
        raise ValueError(f"--core-url must be https://{HOST}:PORT")
    secret = bytes.fromhex(args.upload_key.read_text(encoding="ascii").strip())
    if len(secret) != 32:
        raise ValueError("the upload key must have 32 bytes")
    contexts = {
        name: client_context(args.tls / "ca.pem", args.tls / f"{name}.pem", args.tls / f"{name}.key")
        for name in ("scanner", "parser", "dlp", "sweeper")
    }
    intakes = [HttpsCoreIntake(HOST, core.port, contexts[n]) for n in ("scanner", "parser", "dlp")]
    if not all(intake.accepts_us() for intake in intakes):
        raise ValueError("Core does not accept a stage's certificate")
    host, _, port = args.clamd.rpartition(":")
    stores = [LocalObjectStore(args.state / n) for n in ("quarantine", "intermediate", "evidence")]
    queue = DirectoryQueue(args.state / "queue")
    pipeline = Pipeline(
        stores[0],
        stores[1],
        stores[2],
        queue,
        ClamdScanner(host, int(port)),
        StageIntakes(*intakes),
        config=PipelineConfig(redelivers=True, work_root=args.state / "work"),
    )
    received = args.state / "received"
    received.mkdir(exist_ok=True, mode=0o700)
    cleanups = HttpsCoreCleanups(HOST, core.port, contexts["sweeper"])
    return LocalService(pipeline, queue, stores[0], stores[1], cleanups, secret, received)


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    os.umask(0o077)
    args = _arguments(argv)
    try:
        service = build(args)
    except (OSError, ValueError) as e:
        print(f"cannot start: {e}", file=sys.stderr)
        return 1
    # Ends through the `finally` blocks, which delete the parser's folder.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    service.clean_start()
    service.pipeline.startup(time.time())
    _LOG.info("%d stored file(s) continue", service.resume())
    receiver = server(service, args.port, args.origin)
    threading.Thread(target=receiver.serve_forever, daemon=True).start()
    service.run()  # until the program is stopped; an unexpected error ends it, and make local says so
    return 0


if __name__ == "__main__":
    sys.exit(main())
