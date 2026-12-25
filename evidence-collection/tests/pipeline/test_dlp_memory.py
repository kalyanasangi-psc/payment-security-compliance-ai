"""The DLP stage with too little memory (ADR-0010 amendment 12, point 9)."""

from __future__ import annotations

import subprocess  # noqa: S404 - the limit is for a whole process
import sys
from pathlib import Path

import pytest
from conftest import World, make_world
from psc_dlp import DlpResult

from psc_evidence.pipeline.parser import envelope
from psc_evidence.pipeline.ports import Parsed, ParseJob, ScanResult, ScanVerdict, Stage
from psc_evidence.pipeline.stages import dlp, parse, scan, submit
from psc_evidence.pipeline.worker import limit_memory


class _Clean:
    def version(self) -> str:
        return "clean"

    def scan(self, stream: object, max_bytes: int) -> ScanResult:
        while stream.read(65536):  # type: ignore[attr-defined]
            pass
        return ScanResult(ScanVerdict.CLEAN)


class _Hostile:
    """A parser that was taken over: small JSON that needs gigabytes once decoded."""

    def __init__(self, world: World) -> None:
        self._world = world

    def parse(self, job: ParseJob) -> Parsed:
        import hashlib

        data = envelope(b"[" + b"[]," * 30_000_000 + b"[]]", None)
        self._world.intermediate.put_new(job.output_keys[0], data, "application/json")
        return Parsed(job.output_keys[0], hashlib.sha256(data).hexdigest())


def _until_dlp(world: World) -> None:
    upload, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload, key)
    for stage, body in ((Stage.SCAN, scan), (Stage.PARSE, parse)):
        message = world.queue.receive(stage)
        assert message is not None
        assert body(world.pipeline, message).status == "forwarded"


def _dlp(world: World) -> tuple[str, str | None]:
    message = world.queue.receive(Stage.DLP)
    assert message is not None
    outcome = dlp(world.pipeline, message)
    return outcome.status, outcome.reason


def test_an_engine_without_memory_is_no_verdict_on_the_content(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    world = make_world(tmp_path, _Clean())
    _until_dlp(world)
    full = DlpResult("rejected", world.dlp.ruleset_version, "0" * 64, (), "out of memory", None)
    monkeypatch.setattr(world.dlp, "scan_structured", lambda _value: full)
    assert _dlp(world) == ("failed", "out_of_memory")
    [record] = world.core.uploads.values()
    assert (record.stage, record.failure_reason) == ("failed", "out_of_memory")
    assert world.leftovers() == []


@pytest.mark.skipif(sys.platform != "linux", reason="macOS refuses RLIMIT_AS")
def test_a_document_that_fills_the_memory_fails_only_itself(tmp_path: Path) -> None:
    done = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, __file__, str(tmp_path)], capture_output=True, text=True, timeout=300, check=False
    )
    assert done.stdout.splitlines() == ["('failed', 'out_of_memory')", "('accepted', None)"], done.stderr


def _main(root: Path) -> None:
    worlds = [make_world(root / name, _Clean()) for name in ("hostile", "good")]
    worlds[0].pipeline.parser = _Hostile(worlds[0])
    for world in worlds:
        _until_dlp(world)
    (root / "memory.max").write_text(str(1024**3))
    limit_memory(root / "memory.max")
    for world in worlds:
        print(_dlp(world))


if __name__ == "__main__":
    _main(Path(sys.argv[1]))
