"""Pipeline test support: a real ClamAV (docker) per session and a local pipeline per test.

ClamAV is started from the digest-pinned image in compose.yaml with ``docker run`` on a free
loopback port. If Docker is unavailable or clamd never answers, the tests FAIL; they are never
skipped (TEST_STRATEGY; .claude/rules/testing.md).
"""

from __future__ import annotations

import hashlib
import os
import re
import shutil
import socket
import subprocess  # noqa: S404 - starts the pinned ClamAV container
import sys
import time
from collections.abc import Iterator
from dataclasses import dataclass, field, replace
from pathlib import Path
from uuid import UUID, uuid4

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

from aws_emulator import aws, emulator  # noqa: E402, F401 - fixtures
from psc_dlp import DlpResult  # noqa: E402

from psc_evidence.pipeline.clamav import ClamdScanner  # noqa: E402
from psc_evidence.pipeline.local import InMemoryCoreIntake, LocalObjectStore, LocalStageQueue  # noqa: E402
from psc_evidence.pipeline.ports import Message, ObjectInfo, ScanResult  # noqa: E402
from psc_evidence.pipeline.stages import (  # noqa: E402
    EngineDlp,
    Pipeline,
    PipelineConfig,
    StageOutcome,
    run_until_idle,
    submit,
)

REPO = Path(__file__).resolve().parents[3]
CLAMD_CONF = REPO / "evidence-collection" / "clamav" / "clamd.conf"
CLAMAV_READY_SECONDS = 300  # signature loading can be slow on a cold runner
_IMAGE = re.compile(r"^\s*image:\s*(\S*clamav\S*@sha256:[0-9a-f]{64})\s*$", re.MULTILINE)


def clamav_image() -> str:
    """The digest-pinned ClamAV image from compose.yaml (single source of truth)."""
    match = _IMAGE.search((REPO / "compose.yaml").read_text(encoding="utf-8"))
    assert match, "compose.yaml must pin the clamav image by digest"
    return match.group(1)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


@dataclass
class Clamd:
    scanner: ClamdScanner
    startup_seconds: float


@pytest.fixture(scope="session")
def clamd() -> Iterator[Clamd]:
    docker = shutil.which("docker") or "/opt/homebrew/bin/docker"
    if not Path(docker).exists():
        pytest.fail("docker is required for the ClamAV pipeline tests (not skipped by design)")
    port = _free_port()
    started = time.monotonic()
    run = subprocess.run(  # noqa: S603 - fixed argv
        [
            docker,
            "run",
            "-d",
            "--rm",
            "-p",
            f"127.0.0.1:{port}:3310",
            # The pinned clamd configuration, and no signature updates during tests (the image's
            # bundled database keeps the gate deterministic).
            "-v",
            f"{CLAMD_CONF}:/etc/clamav/clamd.conf:ro",
            "-e",
            "CLAMAV_NO_FRESHCLAMD=true",
            clamav_image(),
        ],
        capture_output=True,
        text=True,
        timeout=900,
        check=False,
    )
    if run.returncode != 0:
        pytest.fail(f"could not start ClamAV: {run.stderr.strip()[:500]}")
    container = run.stdout.strip()
    scanner = ClamdScanner("127.0.0.1", port, connect_timeout=2.0, read_timeout=120.0)
    try:
        deadline = started + CLAMAV_READY_SECONDS
        while not scanner.ping():
            if time.monotonic() > deadline:
                pytest.fail(f"ClamAV not ready after {CLAMAV_READY_SECONDS}s")
            time.sleep(1)
        yield Clamd(scanner, round(time.monotonic() - started, 1))
    finally:
        subprocess.run([docker, "kill", container], capture_output=True, timeout=60, check=False)  # noqa: S603


class SpyDlp:
    """The real engine, counting calls (the gate asserts that rejected uploads never reach it)."""

    def __init__(self) -> None:
        self._engine = EngineDlp()
        self.calls = 0

    @property
    def ruleset_version(self) -> str:
        return self._engine.ruleset_version

    def scan_text(self, text: str) -> DlpResult:
        self.calls += 1
        return self._engine.scan_text(text)

    def scan_structured(self, value: object) -> DlpResult:
        self.calls += 1
        return self._engine.scan_structured(value)

    def scan_seams(self, parts: list[str], separator: str = "\n") -> DlpResult:
        self.calls += 1
        return self._engine.scan_seams(parts, separator)


class UnavailableScanner:
    def __init__(self) -> None:
        self.calls = 0

    def version(self) -> str:
        from psc_evidence.pipeline.ports import ScannerUnavailableError

        self.calls += 1
        raise ScannerUnavailableError("down")

    def scan(self, stream: object, max_bytes: int) -> ScanResult:
        raise AssertionError("not reached")


@dataclass
class World:
    pipeline: Pipeline
    core: InMemoryCoreIntake
    quarantine: LocalObjectStore
    intermediate: LocalObjectStore
    evidence: LocalObjectStore
    queue: LocalStageQueue
    dlp: SpyDlp
    sleeps: list[float] = field(default_factory=list)
    tenant: UUID = field(default_factory=uuid4)

    def upload(self, data: bytes, content_type: str, declared_size: int | None = None) -> tuple[UUID, str]:
        record = self.core.register(self.tenant, content_type, declared_size or max(len(data), 1))
        self.quarantine.put(record.object_key, data, content_type)
        return record.upload_id, record.object_key

    def run(self, data: bytes, content_type: str, declared_size: int | None = None) -> list[StageOutcome]:
        upload_id, key = self.upload(data, content_type, declared_size)
        submit(self.pipeline, upload_id, key)
        return run_until_idle(self.pipeline)

    work_root: Path = field(default_factory=Path)

    def inflate(self, key: str, size: int) -> None:
        """Extends a quarantine object to ``size`` bytes as a sparse file."""
        os.truncate(self.work_root.parent / "quarantine" / key, size)

    def leftovers(self) -> list[str]:
        """Every file left: objects, metadata sidecars, temporary files and parser work dirs."""
        files = [f"{n}:{f}" for n, s in self.stores() for f in s.all_files()]
        work = sorted(str(p.relative_to(self.work_root)) for p in self.work_root.rglob("*"))
        return files + [f"work:{w}" for w in work]

    def stores(self) -> list[tuple[str, LocalObjectStore]]:
        return [
            ("quarantine", self.quarantine),
            ("intermediate", self.intermediate),
            ("evidence", self.evidence),
        ]

    def head(self, key: str) -> ObjectInfo:
        return self.quarantine.head(key)


def make_world(tmp: Path, scanner: object, config: PipelineConfig | None = None) -> World:
    dlp = SpyDlp()
    core = InMemoryCoreIntake(dlp.ruleset_version)
    stores = [LocalObjectStore(tmp / name) for name in ("quarantine", "intermediate", "evidence")]
    queue = LocalStageQueue()
    sleeps: list[float] = []
    pipeline = Pipeline(
        quarantine=stores[0],
        intermediate=stores[1],
        evidence=stores[2],
        queue=queue,
        scanner=scanner,  # type: ignore[arg-type]
        intakes=core.stage_intakes(),
        dlp=dlp,
        config=replace(config or PipelineConfig(backoff_seconds=0.0), work_root=tmp / "work"),
        sleep=sleeps.append,
    )
    (tmp / "work").mkdir(parents=True, exist_ok=True, mode=0o700)  # the parser root must be 0700
    return World(pipeline, core, stores[0], stores[1], stores[2], queue, dlp, sleeps, work_root=tmp / "work")


@pytest.fixture
def world(tmp_path: Path, clamd: Clamd) -> World:
    return make_world(tmp_path, clamd.scanner)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def message(upload_id: UUID, key: str) -> Message:
    return Message(upload_id, key)
