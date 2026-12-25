"""The program inside a parser task (ADR-0010 amendment 12): what it accepts, and when it gives up."""

from __future__ import annotations

import hashlib
import json
import os
import subprocess  # noqa: S404 - runs the program itself
import sys
import threading
import time
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest

from psc_evidence.pipeline import parser_task
from psc_evidence.pipeline.limits import MIB
from psc_evidence.pipeline.parser_task import BadStartError, NameTakenError, NoResultError, read_job

Q, M, REGION = (
    "psc-cell-1-dev-quarantine-eu-central-1-x",
    "psc-cell-1-dev-intermediate-eu-central-1-x",
    "eu-central-1",
)
DATA = b"a,b\n1,2\n"


def _job(base: str | None = None, **changes: Any) -> dict[str, Any]:
    def link(bucket: str, key: str) -> str:
        root = f"{base}/{bucket}" if base else f"https://{bucket}.s3.{REGION}.amazonaws.com"
        return f"{root}/{key}?X-Amz-Signature=secret"

    job = {
        "contentType": "text/csv",
        "owner": "1" * 12,
        "read": link(Q, "t/u/original"),
        "run": "a" * 32,
        "sha256": hashlib.sha256(DATA).hexdigest(),
        "until": int(time.time()) + 60,
        "write": link(M, "t/u/parsed-01"),
    }
    return job | changes


def _env(job: Any) -> dict[str, str]:
    text = job if isinstance(job, str) else json.dumps(job)
    return {
        "PSC_AWS_REGION": REGION,
        "PSC_QUARANTINE_BUCKET": Q,
        "PSC_INTERMEDIATE_BUCKET": M,
        "PSC_PARSE_JOB": text,
    } | {name: os.environ[name] for name in ("TMPDIR",) if name in os.environ}  # as the parser image sets it


def test_the_links_go_to_the_two_buckets_over_tls() -> None:
    job = read_job(_env(_job()))
    assert (job.read.host, job.read.port) == (f"{Q}.s3.{REGION}.amazonaws.com", None)
    assert job.write.target == "/t/u/parsed-01?X-Amz-Signature=secret"
    assert type(parser_task._connect(job.read)).__name__ == "HTTPSConnection"
    assert "secret" not in repr(job) + repr(job.read)


_HOST = f"{Q}.s3.{REGION}.amazonaws.com"


@pytest.mark.parametrize(
    "link",
    [
        f"http://{_HOST}/k?x",
        f"https://{M}.s3.{REGION}.amazonaws.com/k?x",  # the other bucket
        f"https://{_HOST}.evil.test/k?x",
        f"https://evil.test/{_HOST}/k?x",
        f"https://user@{_HOST}/k?x",
        f"https://{_HOST}:8443/k?x",
        f"https://{_HOST}/k?x\r\nHost: evil.test",
        "https://169.254.170.2/v2/credentials",
        f"file://{_HOST}/etc/passwd",
        "",
    ],
)
def test_other_links_are_refused(link: str) -> None:
    with pytest.raises(BadStartError):
        read_job(_env(_job(read=link)))


@pytest.mark.parametrize(
    "job",
    [
        "", "{", "[]", "[" * 100_000,
        _job(extra="x"), {k: v for k, v in _job().items() if k != "run"},
        _job(run="x"), _job(owner=None), _job(sha256="0" * 63), _job(until="soon"),
        _job(until=int(time.time()) + 3600), _job(until=True),
        _job(contentType="text/csv\r\nx: y"),
    ],
)  # fmt: skip
def test_malformed_jobs_are_refused(job: Any) -> None:
    with pytest.raises(BadStartError, match="job"):
        read_job(_env(job))


@pytest.mark.parametrize("name", ["PSC_AWS_REGION", "PSC_QUARANTINE_BUCKET", "PSC_INTERMEDIATE_BUCKET"])
def test_the_tasks_own_settings_are_needed(name: str) -> None:
    for value in ("", "x/y", "a.b"):
        with pytest.raises(BadStartError, match=name):
            read_job(_env(_job()) | {name: value})


@pytest.mark.parametrize("emulator", ["http://10.0.0.1:80", "https://127.0.0.1:80", "http://127.0.0.1"])
def test_an_emulator_elsewhere_is_refused(emulator: str) -> None:
    with pytest.raises(BadStartError, match="emulator"):
        read_job(_env(_job(emulator)), emulator)


class _S3:
    """Answers as told; for what moto does not do."""

    def __init__(self) -> None:
        self.status, self.body, self.announced = 200, DATA, None
        self.put_status, self.location, self.pause = 200, None, 0.0
        self.requests: list[tuple[str, str, dict[str, str], bytes]] = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                outer.requests.append(("GET", self.path, dict(self.headers), b""))
                time.sleep(outer.pause)
                self.send_response(outer.status)
                if outer.location:
                    self.send_header("Location", outer.location)
                if outer.announced != -1:
                    self.send_header("Content-Length", str(outer.announced or len(outer.body)))
                self.end_headers()
                self.wfile.write(outer.body)

            def do_PUT(self) -> None:  # noqa: N802
                body = self.rfile.read(int(self.headers["Content-Length"]))
                outer.requests.append(("PUT", self.path, dict(self.headers), body))
                self.send_response(outer.put_status)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *_: object) -> None:
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()


@pytest.fixture
def s3() -> Iterator[_S3]:
    made = _S3()
    yield made
    made.server.shutdown()
    made.server.server_close()


def _work(s3: _S3, tmp_path: Path, **changes: Any) -> None:
    (tmp_path / "work").mkdir(mode=0o700, exist_ok=True)
    parser_task.work(read_job(_env(_job(s3.url, **changes)), s3.url), work_root=tmp_path / "work")


def test_what_it_sends(s3: _S3, tmp_path: Path) -> None:
    _work(s3, tmp_path)
    [(_, read, asked, _), (_, write, sent, body)] = s3.requests
    assert read.startswith(f"/{Q}/t/u/original?") and write.startswith(f"/{M}/t/u/parsed-01?")
    assert asked["x-amz-expected-bucket-owner"] == sent["x-amz-expected-bucket-owner"] == "1" * 12
    assert (sent["If-None-Match"], sent["x-amz-meta-run"]) == ("*", "a" * 32)
    assert sent["Content-Type"] == "application/json" and body.startswith(b'{"document":')


def test_other_bytes_are_not_parsed(s3: _S3, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    def never(*_: object, **__: object) -> None:
        raise AssertionError("parsed")

    monkeypatch.setattr(parser_task, "run_sandboxed", never)
    _work(s3, tmp_path, sha256="0" * 64)
    assert json.loads(s3.requests[-1][3])["rejected"] == "object_changed"


@pytest.mark.parametrize(
    "change",
    [
        {"announced": len(DATA) + 5},  # broken off: not a changed file
        {"announced": 201 * MIB},
        {"announced": -1},
        {"status": 403},
        {"status": 302, "location": "http://127.0.0.1:1/"},
        {"status": 206},
    ],
)
def test_a_download_that_fails_gives_no_result(s3: _S3, tmp_path: Path, change: dict[str, Any]) -> None:
    for name, value in change.items():
        setattr(s3, name, value)
    with pytest.raises(NoResultError):
        _work(s3, tmp_path)
    assert [method for method, *_ in s3.requests] == ["GET"]


@pytest.mark.parametrize(
    ("status", "error"),
    [(412, NameTakenError), (409, NoResultError), (403, NoResultError), (307, NoResultError)],
)
def test_an_upload_that_fails(s3: _S3, tmp_path: Path, status: int, error: type[Exception]) -> None:
    s3.put_status = status
    with pytest.raises(error):
        _work(s3, tmp_path)


def _run(env: dict[str, str], *arguments: str) -> subprocess.CompletedProcess[str]:
    command = [sys.executable, "-I", "-m", "psc_evidence.pipeline.parser_task", *arguments]
    return subprocess.run(  # noqa: S603 - fixed argv
        command,
        env=env | {"PATH": os.environ["PATH"]},
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )


def test_the_program_ends_itself_at_its_deadline(s3: _S3) -> None:
    s3.pause = 30.0
    begun = time.monotonic()
    done = _run(_env(_job(s3.url, until=int(time.time()) + 2)), "--emulator", s3.url)
    assert done.returncode == parser_task.EXIT_DEADLINE and time.monotonic() - begun < 20
    assert "deadline" in done.stderr
    done = _run(_env(_job(s3.url, until=1)), "--emulator", s3.url)
    assert done.returncode == parser_task.EXIT_DEADLINE


@pytest.mark.skipif(sys.platform != "linux", reason="needs /proc")
def test_the_child_cannot_read_the_links() -> None:
    probe = "open(f'/proc/{__import__('os').getppid()}/environ', 'rb').read()"
    code = (
        "import subprocess, sys; from psc_evidence.pipeline import parser_task as t\n"
        "run = lambda: subprocess.run([sys.executable, '-c', sys.argv[1]], capture_output=True).returncode\n"
        "before = run(); t._hide_memory(); print(before, run())"
    )
    done = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-c", code, probe], capture_output=True, text=True, timeout=60, check=False
    )
    assert done.stdout == "0 1\n", done.stderr


def test_what_the_program_prints_names_no_link(s3: _S3) -> None:
    s3.status = 500
    done = _run(_env(_job(s3.url)), "--emulator", s3.url)
    assert (done.returncode, done.stderr) == (
        parser_task.EXIT_NO_RESULT,
        "parser task: no result: download\n",
    )
    s3.status, s3.put_status = 200, 412
    assert _run(_env(_job(s3.url)), "--emulator", s3.url).returncode == parser_task.EXIT_NAME_TAKEN
    done = _run(_env(_job(read="https://evil.test/secret")))
    assert (done.returncode, done.stderr) == (parser_task.EXIT_BAD_START, "parser task: cannot start: link\n")


def test_without_a_writable_directory_the_settings_are_wrong(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    """A wrong image must count as the platform's fault, not as that of every tenant's file."""

    def none() -> str:
        raise FileNotFoundError("no usable temporary directory")

    monkeypatch.setattr(parser_task.tempfile, "gettempdir", none)
    assert parser_task.main([]) == parser_task.EXIT_BAD_START
    assert "no writable directory" in capsys.readouterr().err


def test_root_is_refused(monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]) -> None:
    monkeypatch.setattr(os, "geteuid", lambda: 0)
    monkeypatch.setattr(sys, "excepthook", sys.excepthook)
    monkeypatch.setattr(threading, "excepthook", threading.excepthook)
    assert parser_task.main([]) == parser_task.EXIT_BAD_START
    assert "root" in capsys.readouterr().err


def test_the_time_for_a_file_fits_into_its_links() -> None:
    from psc_evidence.pipeline.aws_parser import LINK_SECONDS

    assert parser_task.PARSE_SECONDS + parser_task.OCR_SECONDS <= LINK_SECONDS - 240


def test_it_uses_no_aws_library() -> None:
    code = (
        "import sys, psc_evidence.pipeline.parser_task as _\n"
        "print('botocore' in sys.modules, 'urllib3' in sys.modules)"
    )
    done = subprocess.run([sys.executable, "-I", "-c", code], capture_output=True, text=True, check=True)  # noqa: S603
    assert done.stdout == "False False\n"
