"""Parser limits, one test each, through the real sandbox child (python -I -m ...).

Content limits run at their defaults where that is cheap; the archive total-size test lowers the
limit so the test stays fast (the gate exercises the 100 MB default). The input limit is the
published upload limit (209,715,200 bytes).
"""

from __future__ import annotations

import io
import json
import os
import signal
import struct
import subprocess  # noqa: S404 - runs the sandbox bootstrap with a fixed argv
import sys
import time
import warnings
import zipfile
from pathlib import Path

import pytest
from malicious_corpus import ratio_bomb, zip_of

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.parser import (
    ParseRejectedError,
    dumps,
    loads,
    parse_bytes,
    run_sandboxed,
    sweep_workdirs,
)

TEXT = b"evidence line\n"
DEFAULTS = ParserLimits()


def _reason(data: bytes, content_type: str, limits: ParserLimits = DEFAULTS) -> str | None:
    return run_sandboxed(data, content_type, limits).reason


def test_archive_depth() -> None:
    two = zip_of([("l2.zip", zip_of([("a.txt", TEXT)]))])
    assert _reason(two, "application/zip") is None
    three = zip_of([("l2.zip", zip_of([("l3.zip", zip_of([("a.txt", TEXT)]))]))])
    assert _reason(three, "application/zip") == codes.ARCHIVE_TOO_DEEP


def test_entry_count() -> None:
    assert _reason(zip_of([(f"f{i}.txt", TEXT) for i in range(1000)]), "application/zip") is None
    assert (
        _reason(zip_of([(f"f{i}.txt", TEXT) for i in range(1001)]), "application/zip")
        == codes.TOO_MANY_ENTRIES
    )


def test_entry_count_includes_nested_archives() -> None:
    inner = zip_of([(f"i{i}.txt", TEXT) for i in range(600)])
    outer = zip_of([("inner.zip", inner)] + [(f"o{i}.txt", TEXT) for i in range(500)])
    assert _reason(outer, "application/zip") == codes.TOO_MANY_ENTRIES


def test_compression_ratio() -> None:
    assert _reason(ratio_bomb(), "application/zip") == codes.COMPRESSION_RATIO


def test_uncompressed_total() -> None:
    limits = ParserLimits(archive_max_uncompressed=1_000_000)
    block = b"".join(b"%06d,some evidence text\n" % i for i in range(30_000))  # ~0.75 MB
    assert _reason(zip_of([("a.txt", block)]), "application/zip", limits) is None
    assert (
        _reason(zip_of([("a.txt", block), ("b.txt", block)]), "application/zip", limits)
        == codes.ARCHIVE_TOO_LARGE
    )


def test_input_size() -> None:
    limits = ParserLimits(max_input_bytes=1000)
    assert _reason(b"a" * 1001, "text/plain", limits) == codes.TOO_LARGE


@pytest.mark.parametrize(
    "name", ["../a.txt", "a/../../b.txt", "/abs.txt", "C:\\win.txt", "a\\b.txt", "./a.txt"]
)
def test_unsafe_paths(name: str) -> None:
    assert _reason(zip_of([(name, TEXT)]), "application/zip") == codes.UNSAFE_PATH


def test_duplicate_entries() -> None:
    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        data = zip_of([("a.txt", TEXT), ("a.txt", TEXT)])
    assert _reason(data, "application/zip") == codes.DUPLICATE_ENTRY


def _patch_central(data: bytes, index: int, field_offset: int, fmt: str, value: int) -> bytes:
    position = -1
    for _ in range(index + 1):
        position = data.index(b"PK\x01\x02", position + 1)
    out = bytearray(data)
    struct.pack_into(fmt, out, position + field_offset, value)
    return bytes(out)


def test_overlapping_entries() -> None:
    data = zip_of([("a.txt", TEXT), ("b.txt", TEXT)])
    overlapping = _patch_central(data, 1, 42, "<I", 0)  # entry 2 points at entry 1's header
    assert _reason(overlapping, "application/zip") == codes.OVERLAPPING_ENTRIES


def test_encrypted_entries() -> None:
    data = zip_of([("a.txt", TEXT)])
    flags = struct.unpack_from("<H", data, data.index(b"PK\x01\x02") + 8)[0]
    encrypted = _patch_central(data, 0, 8, "<H", flags | 0x01)
    assert _reason(encrypted, "application/zip") == codes.ENCRYPTED_ARCHIVE


def test_unsupported_compression() -> None:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_BZIP2) as archive:
        archive.writestr("a.txt", TEXT)
    assert _reason(buffer.getvalue(), "application/zip") == codes.UNSUPPORTED_COMPRESSION


def test_json_depth() -> None:
    assert _reason(b"[" * 32 + b"]" * 32, "application/json") is None
    assert _reason(b"[" * 33 + b"]" * 33, "application/json") == codes.JSON_TOO_DEEP
    assert _reason(b'{"a": "[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[["}', "application/json") is None


def test_json_constants_and_huge_integers() -> None:
    assert _reason(b"[NaN]", "application/json") == codes.MALFORMED_JSON
    assert _reason(b"1" * 10_000, "application/json") == codes.MALFORMED_JSON


def test_xml_doctype_and_depth() -> None:
    assert (
        _reason(b'<!DOCTYPE a SYSTEM "http://example.invalid/a.dtd"><a/>', "application/xml")
        == codes.XML_DOCTYPE
    )
    deep = b"<a>" * 33 + b"x" + b"</a>" * 33
    assert _reason(deep, "application/xml") == codes.XML_TOO_DEEP


def test_magic_bytes_against_declared_type() -> None:
    assert _reason(b"\x1f\x8b\x08\x00synthetic", "text/plain") == codes.TYPE_MISMATCH
    assert _reason(b"not an archive", "application/zip") == codes.TYPE_MISMATCH
    assert _reason(b"PK\x03\x04", "text/csv") == codes.TYPE_MISMATCH
    # PDF and OOXML are parsed since 1.5c-2: a truncated PDF is malformed, text is not a package.
    assert _reason(b"%PDF-1.7", "application/pdf") == codes.PDF_MALFORMED
    assert _reason(b"x", "application/vnd.openxmlformats-officedocument.wordprocessingml.document") == (
        codes.TYPE_MISMATCH
    )
    # Legacy binary and macro-enabled Office types stay unsupported.
    for legacy in (
        "application/msword",
        "application/vnd.ms-excel",
        "application/vnd.ms-powerpoint",
        "application/vnd.ms-word.document.macroenabled.12",
        "application/vnd.ms-excel.sheet.macroenabled.12",
    ):
        assert _reason(b"x", legacy) == codes.UNSUPPORTED_TYPE


def test_wall_clock_timeout() -> None:
    limits = ParserLimits(wall_seconds=1.0)
    command = (sys.executable, "-I", "-c", "import time; time.sleep(30)")
    assert run_sandboxed(TEXT, "text/plain", limits, command=command).reason == codes.PARSE_TIMEOUT


def test_cpu_limit() -> None:
    # Memory is set high so only the CPU limit (SIGXCPU) can stop these children.
    limits = ParserLimits(cpu_seconds=1, memory_bytes=4096 * 1024 * 1024, wall_seconds=60.0)
    spin = (
        sys.executable,
        "-I",
        "-c",
        "from psc_evidence.pipeline.parser import harden, ParserLimits; "
        "harden(ParserLimits(cpu_seconds=1, memory_bytes=4096 * 1024 * 1024))\nwhile True: pass",
    )
    assert run_sandboxed(TEXT, "text/plain", limits, command=spin).reason == codes.PARSE_RESOURCE_LIMIT
    row = b"2026-12-07,host,event,ticket,status\n"
    assert _reason(row * (80 * 1024 * 1024 // len(row)), "text/csv", limits) == codes.PARSE_RESOURCE_LIMIT


def test_memory_limit() -> None:
    limits = ParserLimits(memory_bytes=160 * 1024 * 1024, wall_seconds=120.0)
    floats = b"[" + b",".join([b"1.5"] * 8_000_000) + b"]"  # ~32 MB of text, ~260 MB as objects
    assert _reason(floats, "application/json", limits) == codes.PARSE_RESOURCE_LIMIT


def test_output_size_limit() -> None:
    limits = ParserLimits(output_bytes=1024 * 1024)
    assert _reason(b"evidence text line\n" * 200_000, "text/plain", limits) == codes.PARSE_RESOURCE_LIMIT


def test_crash_is_rejected() -> None:
    command = (sys.executable, "-I", "-c", "import os; os.abort()")
    assert run_sandboxed(TEXT, "text/plain", DEFAULTS, command=command).reason == codes.PARSE_CRASHED


def test_forged_child_output_is_not_trusted() -> None:
    script = (
        "import sys,json; a=sys.argv; "
        "open(a[a.index('--out')+1],'w').write(json.dumps({'ok':True,'document':{'x':1}}))"
    )
    command = (sys.executable, "-I", "-c", script)
    assert run_sandboxed(TEXT, "text/plain", DEFAULTS, command=command).reason == codes.PARSE_OUTPUT_INVALID


_PROBE = """
import json, sys
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.parser import harden
harden(ParserLimits(open_files=16))
results = {}
def attempt(name, action):
    try:
        action()
        results[name] = "allowed"
    except PermissionError:
        results[name] = "blocked"
    except OSError as e:
        results[name] = "oserror"
import socket, subprocess, os
attempt("socket", lambda: socket.socket())
attempt("connect", lambda: socket.create_connection(("127.0.0.1", 9), timeout=1))
attempt("dns", lambda: socket.getaddrinfo("example.invalid", 443))
attempt("subprocess", lambda: subprocess.run(["/bin/echo", "x"], check=False))
attempt("system", lambda: os.system("true"))
def interpreter():
    import _interpreters
    _interpreters.create()
attempt("interpreter", interpreter)
attempt("renamed", lambda: sys.audit("import", "x._interpreters", None, None, None, None))
handles = []
def many_files():
    for _ in range(64):
        handles.append(open(sys.executable, "rb"))
attempt("files", many_files)
sys.stdout.write(json.dumps(results))
"""


def test_sandbox_blocks_network_processes_and_files() -> None:
    probe = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-I", "-c", _PROBE], capture_output=True, text=True, timeout=60, check=False
    )
    assert probe.returncode == 0, probe.stderr[-2000:]
    results = json.loads(probe.stdout)
    assert results == {
        "socket": "blocked",
        "connect": "blocked",
        "dns": "blocked",
        "subprocess": "blocked",
        "system": "blocked",
        "interpreter": "blocked",
        "renamed": "blocked",
        "files": "oserror",
    }


def test_parse_bytes_shapes() -> None:
    doc = parse_bytes(b"a,b\n1,2\n", "text/csv", DEFAULTS)
    assert doc == {
        "format": "csv",
        "units": [{"name": "", "format": "csv", "content": [["a", "b"], ["1", "2"]]}],
    }
    with pytest.raises(ParseRejectedError):
        parse_bytes(b"\x00\x01", "text/plain", DEFAULTS)


def _writes(payload_code: str) -> tuple[str, ...]:
    script = "import os, sys; a=sys.argv; out=a[a.index('--out')+1]; " + payload_code
    return (sys.executable, "-I", "-c", script)


def test_child_reasons_are_allowlisted() -> None:
    forged = _writes("open(out,'w').write('{\"rejected\":\"accepted\"}')")
    assert run_sandboxed(TEXT, "text/plain", DEFAULTS, command=forged).reason == codes.PARSE_OUTPUT_INVALID
    real = _writes("open(out,'w').write('{\"rejected\":\"polyglot\"}')")
    assert run_sandboxed(TEXT, "text/plain", DEFAULTS, command=real).reason == codes.POLYGLOT


def test_symlinked_child_output_is_not_followed(tmp_path: Path) -> None:
    target = tmp_path / "elsewhere.json"
    target.write_text('{"document":{"format":"text","units":[]}}')
    link = _writes(f"os.symlink({str(target)!r}, out)")
    assert run_sandboxed(TEXT, "text/plain", DEFAULTS, command=link).reason == codes.PARSE_OUTPUT_INVALID


def test_child_output_is_returned_without_reserialising() -> None:
    result = run_sandboxed(b'{"b": 1, "a": [1.5, "x"]}', "application/json", DEFAULTS)
    assert (
        result.output
        == b'{"format":"json","units":[{"content":{"a":[1.5,"x"],"b":1},"format":"json","name":""}]}'
    )


def test_output_cap_is_four_times_the_input_limit() -> None:
    assert ParserLimits(max_input_bytes=1000).output_cap == 4000
    assert DEFAULTS.output_cap == min(DEFAULTS.output_bytes, 4 * DEFAULTS.max_input_bytes)
    oversized = _writes("open(out,'w').write('{\"document\":' + '\"' + 'x' * 5000 + '\"}')")
    small = ParserLimits(max_input_bytes=1000)
    assert run_sandboxed(TEXT, "text/plain", small, command=oversized).reason == codes.PARSE_OUTPUT_INVALID


def test_non_finite_numbers_are_rejected() -> None:
    for payload in (b"[1e999]", b"[-1e400]", b"[NaN]", b"[Infinity]"):
        assert _reason(payload, "application/json") == codes.MALFORMED_JSON
    with pytest.raises(ValueError):
        dumps({"v": float("inf")})
    with pytest.raises(ValueError):
        loads(b'{"v": 1e999}')


_AS_FATAL = """
import resource, sys
real = resource.setrlimit
def refuse_as(which, limits):
    if which == resource.RLIMIT_AS:
        raise ValueError("refused")
    return real(which, limits)
resource.setrlimit = refuse_as
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.parser import harden
try:
    harden(ParserLimits(), require_address_limit=True)  # what the Linux default requires
except RuntimeError:
    print("fatal")
else:
    print("continued")
"""


def test_rlimit_as_failure_is_fatal_off_macos() -> None:
    probe = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-I", "-c", _AS_FATAL], capture_output=True, text=True, timeout=60, check=False
    )
    assert probe.stdout.strip() == "fatal", probe.stderr[-2000:]


def test_workdirs_live_under_the_root_and_are_removed(tmp_path: Path) -> None:
    root = tmp_path / "work"
    assert run_sandboxed(TEXT, "text/plain", DEFAULTS, work_root=root).reason is None
    assert list(root.iterdir()) == []
    stale = root / "psc-parse-stale"
    stale.mkdir()
    (root / "unrelated").mkdir()
    assert sweep_workdirs(root, older_than=60) == 0
    assert sweep_workdirs(root, older_than=60, now=time.time() + 120) == 1
    assert sorted(p.name for p in root.iterdir()) == ["unrelated"]


# Inputs the pinned clamd now stops at scan (Heuristics.Broken.*): the parser's own polyglot and
# magic-byte checks must still hold if they ever get past the scanner.
@pytest.mark.parametrize(
    ("data", "content_type", "reason"),
    [
        (b"GIF89a\x01\x00\x01\x00" + zip_of([("a.txt", TEXT)]), "application/zip", codes.POLYGLOT),
        (b"\x89PNG\r\n\x1a\n" + b"\x00" * 32, "text/csv", codes.TYPE_MISMATCH),
        (
            zip_of([("data.csv", b"\x7fELF\x02\x01\x01" + b"\x00" * 64)]),
            "application/zip",
            codes.TYPE_MISMATCH,
        ),
    ],
)
def test_parser_checks_behind_the_scanner(data: bytes, content_type: str, reason: str) -> None:
    with pytest.raises(ParseRejectedError) as rejected:
        parse_bytes(data, content_type, DEFAULTS)
    assert rejected.value.reason == reason


def test_input_and_scan_caps_match_the_published_upload_limit() -> None:
    from psc_evidence.pipeline.limits import SCAN_MAX_BYTES, UPLOAD_MAX_BYTES

    assert UPLOAD_MAX_BYTES == 209_715_200  # OpenAPI createUpload sizeBytes.maximum, Core MAX_BYTES
    assert SCAN_MAX_BYTES == DEFAULTS.max_input_bytes == UPLOAD_MAX_BYTES
    assert DEFAULTS.archive_max_uncompressed == 100 * 1024 * 1024  # separate, unchanged
    assert DEFAULTS.output_cap == 4 * UPLOAD_MAX_BYTES
    assert DEFAULTS.memory_bytes >= 3 * 1024 * 1024 * 1024


def test_clamd_limits_are_above_the_cap() -> None:
    from psc_evidence.pipeline.limits import SCAN_MAX_BYTES

    conf = (Path(__file__).resolve().parents[2] / "clamav" / "clamd.conf").read_text()
    values = dict(line.split(None, 1) for line in conf.splitlines() if line and not line.startswith("#"))

    def size(name: str) -> int:
        raw = values[name].strip()
        return int(raw[:-1]) * 1024 * 1024 if raw.endswith("M") else int(raw)

    for name in ("StreamMaxLength", "MaxFileSize", "MaxScanSize"):
        assert size(name) > SCAN_MAX_BYTES, name


def test_the_child_does_not_outlive_a_stopped_stage(tmp_path: Path) -> None:
    pid = tmp_path / "pid"
    code = f"import os, time; open({str(pid)!r}, 'w').write(str(os.getpid())); time.sleep(60)"

    def stop(*_: object) -> None:
        raise SystemExit

    before = signal.signal(signal.SIGALRM, stop)
    signal.setitimer(signal.ITIMER_REAL, 2.0)
    try:
        with pytest.raises(SystemExit):
            run_sandboxed(
                TEXT,
                "text/plain",
                DEFAULTS,
                command=[sys.executable, "-c", code],
                work_root=tmp_path / "work",
            )
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, before)
    with pytest.raises(ProcessLookupError):
        os.kill(int(pid.read_text()), 0)
    assert list((tmp_path / "work").iterdir()) == []
