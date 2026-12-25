"""The program of an isolated parser task (ADR-0010 stage 3, amendment 12): one file, then it ends.

``python -I -m psc_evidence.pipeline.parser_task`` in a Fargate task that has no AWS role, no credentials
and no way to Core. The launcher (:mod:`.aws_parser`) hands it one job in the environment variable
``PSC_PARSE_JOB``: a link to read the upload and a link to create one output object. It

1. downloads the file and checks that these are the bytes the scanner saw;
2. parses it with :func:`.parser.run_sandboxed`, whose child process and limits stay as a second layer;
3. writes one object: the parse stage's envelope, or ``{"parserVersion": ..., "rejected": <reason>}``.

Nobody trusts this program once it has opened the file: the launcher reads and judges the object itself.
The links are secrets while they are valid, so nothing here prints one, or an exception's text.
"""

from __future__ import annotations

import argparse
import ctypes
import hashlib
import http.client
import json
import os
import re
import ssl
import sys
import tempfile
import threading
import time
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, replace
from pathlib import Path
from urllib.parse import urlsplit

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import OcrConfig, Tesseract
from psc_evidence.pipeline.parser import PARSER_VERSION, dumps, envelope, run_sandboxed

JOB_VARIABLE = "PSC_PARSE_JOB"
# The links live for 15 minutes (aws_parser.LINK_SECONDS). The child has 120 s of CPU time anyway; what
# is left after both budgets is for starting the task and for the transfers.
PARSE_SECONDS = 180.0
OCR_SECONDS = 480.0

EXIT_WRITTEN, EXIT_BAD_START, EXIT_NO_RESULT, EXIT_NAME_TAKEN, EXIT_DEADLINE = 0, 2, 3, 4, 5
LONGEST_LIFE = 1200  # seconds; a later end is not believed
_TIMEOUT = 60  # of one network operation
_CHUNK = 1024 * 1024
_LOOPBACK = frozenset({"127.0.0.1", "localhost", "::1"})
_FIELDS = {"contentType", "owner", "read", "run", "sha256", "until", "write"}


class BadStartError(Exception):
    """The job or the task's own settings are wrong. Names what, never a value."""


class NoResultError(Exception):
    """The job could not be finished; the launcher starts another task."""


class NameTakenError(Exception):
    """An object with the output's name exists already."""


@dataclass(frozen=True, slots=True, repr=False)
class Link:
    host: str
    port: int | None  # an emulator's; else https
    target: str


@dataclass(frozen=True, slots=True, repr=False)
class Job:
    read: Link
    write: Link
    sha256: str
    content_type: str
    owner: str
    run: str
    until: int


def _setting(env: Mapping[str, str], name: str, pattern: str) -> str:
    value = env.get(name, "")
    if not re.fullmatch(pattern, value):
        raise BadStartError(name)
    return value


def read_job(env: Mapping[str, str], emulator: str | None = None) -> Job:
    region = _setting(env, "PSC_AWS_REGION", r"[a-z]{2}(-[a-z]+)+-[0-9]")
    buckets = [
        _setting(env, f"PSC_{kind}_BUCKET", r"[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
        for kind in ("QUARANTINE", "INTERMEDIATE")
    ]
    try:
        raw = json.loads(env.get(JOB_VARIABLE, ""))
    except (ValueError, RecursionError):
        raise BadStartError("job") from None
    if not isinstance(raw, dict) or set(raw) != _FIELDS:
        raise BadStartError("job")
    until = raw.pop("until")
    if (
        type(until) is not int
        or until > time.time() + LONGEST_LIFE
        or not all(isinstance(v, str) for v in raw.values())
    ):
        raise BadStartError("job")
    patterns = {
        "contentType": r"[a-z0-9.+-]{1,64}/[a-z0-9.+-]{1,96}",
        "owner": r"[0-9]{12}",
        "run": r"[0-9a-f]{32}",
        "sha256": r"[0-9a-f]{64}",
    }
    if not all(re.fullmatch(pattern, raw[name]) for name, pattern in patterns.items()):
        raise BadStartError("job")
    read, write = (
        _link(raw[name], bucket, region, emulator)
        for name, bucket in zip(("read", "write"), buckets, strict=True)
    )
    return Job(read, write, raw["sha256"], raw["contentType"], raw["owner"], raw["run"], until)


def _link(url: str, bucket: str, region: str, emulator: str | None) -> Link:
    """Only S3's own address of this bucket."""
    if not re.fullmatch(r"[!-~]{1,8192}", url):
        raise BadStartError("link")
    parts = urlsplit(url)
    target = f"{parts.path}?{parts.query}"
    if emulator is not None:
        base = urlsplit(emulator)
        if base.scheme != "http" or base.hostname not in _LOOPBACK or base.port is None:
            raise BadStartError("emulator")
        if (parts.scheme, parts.netloc) != ("http", base.netloc) or not parts.path.startswith(f"/{bucket}/"):
            raise BadStartError("link")
        return Link(base.hostname, base.port, target)
    host = f"{bucket}.s3.{region}.amazonaws.com"
    if parts.scheme != "https" or parts.netloc != host:
        raise BadStartError("link")
    return Link(host, None, target)


def _connect(link: Link) -> http.client.HTTPConnection:
    """http.client uses no proxy and follows no redirect."""
    if link.port is not None:
        return http.client.HTTPConnection(link.host, link.port, timeout=_TIMEOUT)
    return http.client.HTTPSConnection(link.host, timeout=_TIMEOUT, context=ssl.create_default_context())


def download(job: Job, max_bytes: int) -> bytes:
    connection = _connect(job.read)
    try:
        connection.request("GET", job.read.target, headers={"x-amz-expected-bucket-owner": job.owner})
        answer = connection.getresponse()
        size = answer.length
        if answer.status != 200 or size is None or size > max_bytes:
            raise NoResultError("download")
        data = bytearray()
        while len(data) < size and (chunk := answer.read(min(_CHUNK, size - len(data)))):
            data += chunk
        if len(data) != size:
            raise NoResultError("download broken off")
        return bytes(data)
    except (OSError, http.client.HTTPException):
        raise NoResultError("download") from None
    finally:
        connection.close()


def upload(job: Job, data: bytes) -> None:
    headers = {
        "Content-Type": "application/json",
        "If-None-Match": "*",
        "x-amz-expected-bucket-owner": job.owner,
        "x-amz-meta-run": job.run,
    }
    connection = _connect(job.write)
    try:
        connection.request("PUT", job.write.target, body=data, headers=headers)
        status = connection.getresponse().status
    except (OSError, http.client.HTTPException):
        raise NoResultError("upload") from None
    finally:
        connection.close()
    if status == 412:
        raise NameTakenError
    if status != 200:
        raise NoResultError("upload")


def rejection(reason: str) -> bytes:
    return dumps({"parserVersion": PARSER_VERSION, "rejected": reason})


def work(
    job: Job,
    limits: ParserLimits | None = None,
    *,
    command: Sequence[str] | None = None,
    work_root: Path | None = None,
) -> None:
    """``command`` as in :func:`run_sandboxed` (tests only)."""
    limits = limits or ParserLimits()
    limits = replace(limits, wall_seconds=min(limits.wall_seconds, PARSE_SECONDS))
    data = download(job, limits.max_input_bytes)
    if hashlib.sha256(data).hexdigest() != job.sha256:
        upload(job, rejection(codes.OBJECT_CHANGED))
        return
    ocr = Tesseract(OcrConfig(total_seconds=OCR_SECONDS))
    result = run_sandboxed(data, job.content_type, limits, command=command, work_root=work_root, ocr=ocr)
    del data
    if result.output is None:
        upload(job, rejection(result.reason or codes.PARSE_OUTPUT_INVALID))
    else:
        upload(job, envelope(result.output, result.ocr_version))


def _end_at(until: int) -> None:
    """Ends the task when its links do, also if the launcher is gone. A thread, because the first process
    of a container ignores a signal it has no handler for, and the main thread is waiting."""

    def end() -> None:
        _say("deadline")
        os._exit(EXIT_DEADLINE)

    timer = threading.Timer(max(until - time.time(), 0), end)
    timer.daemon = True
    timer.start()


def _hide_memory() -> None:
    """The child runs as the same user. On Linux it could read the links from this process in /proc."""
    if sys.platform == "linux":
        pr_set_dumpable = 4
        if ctypes.CDLL(None, use_errno=True).prctl(pr_set_dumpable, 0, 0, 0, 0) != 0:
            raise BadStartError("process protection")


def _say(text: str) -> None:
    print(f"parser task: {text}", file=sys.stderr, flush=True)


def main(argv: Sequence[str] | None = None) -> int:
    arguments = argparse.ArgumentParser(prog="psc-parser-task")
    arguments.add_argument("--emulator", help="tests only: an AWS emulator on this machine")
    emulator = arguments.parse_args(argv).emulator
    sys.excepthook = lambda kind, *_: _say(f"ended: {kind.__name__}")
    threading.excepthook = lambda a: _say(f"thread ended: {a.exc_type.__name__}")
    if os.geteuid() == 0:
        _say("must not run as root")
        return EXIT_BAD_START
    try:
        tempfile.gettempdir()  # tries to write there
    except FileNotFoundError:
        _say("no writable directory")
        return EXIT_BAD_START
    try:
        _hide_memory()
        job = read_job(os.environ, emulator)
    except BadStartError as e:
        _say(f"cannot start: {e}")
        return EXIT_BAD_START
    _end_at(job.until)
    try:
        work(job)
    except NameTakenError:
        _say("the output name is taken")
        return EXIT_NAME_TAKEN
    except NoResultError as e:
        _say(f"no result: {e}")
        return EXIT_NO_RESULT
    return EXIT_WRITTEN


if __name__ == "__main__":
    sys.exit(main())
