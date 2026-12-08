"""Synthetic malicious-file corpus for release gate #28, generated at test time.

Nothing harmful is committed: the EICAR anti-virus test string is assembled from fragments at
runtime (the source never contains it contiguously), and archives, bombs and polyglots are built
in memory from a fixed seed. Each item names the stage and reason code that must stop it.
"""

from __future__ import annotations

import io
import random
import struct
import sys
import warnings
import zipfile
from collections.abc import Callable
from dataclasses import dataclass

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import SCAN_MAX_BYTES, ParserLimits

SEED = 20261207
MIB = 1024 * 1024


def eicar() -> bytes:
    """The EICAR test string, assembled at runtime (harmless by definition, detected by every AV)."""
    head = "}7)CC7)^P(45XZP\\4[PA@%P!O5X"[::-1]
    tail = "-".join(["$EICAR", "STANDARD", "ANTIVIRUS", "TEST", "FILE!$H+H*"])
    return (head + tail).encode("ascii")


def zip_of(entries: list[tuple[str, bytes]], *, level: int = 6) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED, compresslevel=level) as archive:
        for name, data in entries:
            archive.writestr(
                zipfile.ZipInfo(name, date_time=(2026, 12, 7, 0, 0, 0)), data, zipfile.ZIP_DEFLATED
            )
    return buffer.getvalue()


def symlink_zip() -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        info = zipfile.ZipInfo("link.txt", date_time=(2026, 12, 7, 0, 0, 0))
        info.external_attr = (0o120777 << 16) | 0
        archive.writestr(info, b"/etc/passwd")
    return buffer.getvalue()


def _compressible_block(size: int, rng: random.Random) -> bytes:
    """Text that deflates roughly 10-40x: a little entropy per line, the rest constant."""
    pad = "x" * 90
    lines = []
    total = 0
    while total < size:
        line = f"{rng.getrandbits(24):06x},{pad}\n"
        lines.append(line)
        total += len(line)
    return "".join(lines).encode("ascii")[:size]


def total_size_bomb() -> bytes:
    """Entries under the ratio limit whose total exceeds the 100 MB uncompressed limit."""
    block = _compressible_block(10 * MIB, random.Random(SEED))  # noqa: S311 - synthetic data
    return zip_of([(f"part-{i:02d}.txt", block) for i in range(11)], level=1)


def ratio_bomb() -> bytes:
    """One 20 MiB entry of spaces: a ratio far above 100, a total well under 100 MB."""
    return zip_of([("big.txt", b" " * (20 * MIB))], level=9)


def binary_noise() -> bytes:
    rng = random.Random(SEED)  # noqa: S311 - synthetic data
    return b"\x01" + rng.randbytes(4096) + b"\x00\x00"


def nested_zip(levels: int) -> bytes:
    data = zip_of([("a.txt", b"evidence\n")])
    for level in range(levels):
        data = zip_of([(f"level-{level}.zip", data)])
    return data


def _patch_central(data: bytes, index: int, field_offset: int, fmt: str, value: int) -> bytes:
    position = -1
    for _ in range(index + 1):
        position = data.index(b"PK\x01\x02", position + 1)
    out = bytearray(data)
    struct.pack_into(fmt, out, position + field_offset, value)
    return bytes(out)


def overlapping_zip() -> bytes:
    """Two central entries pointing at one local header (the non-recursive zip bomb shape)."""
    data = zip_of([("a.txt", b"evidence one\n"), ("b.txt", b"evidence two\n")])
    return _patch_central(data, 1, 42, "<I", 0)


def encrypted_zip() -> bytes:
    """An entry flagged as encrypted (local and central headers)."""
    data = bytearray(zip_of([("a.txt", b"evidence\n")]))
    central = data.index(b"PK\x01\x02")
    flags = struct.unpack_from("<H", data, central + 8)[0] | 0x01
    struct.pack_into("<H", data, central + 8, flags)
    struct.pack_into("<H", data, 6, flags)
    return bytes(data)


def duplicate_zip() -> bytes:
    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        return zip_of([("a.txt", b"one\n"), ("a.txt", b"two\n")])


def floats_json() -> bytes:
    return b"[" + b",".join([b"1.5"] * 8_000_000) + b"]"  # ~32 MB of text, ~260 MB as objects


def substituted_intermediate() -> bytes:
    """A well-formed parse output that the parser never wrote."""
    return (
        b'{"document":{"format":"text","units":[{"content":"substituted","format":"text","name":""}]},'
        b'"parserVersion":"psc-parser-1.0.0"}'
    )


def _writes_output(payload: str) -> tuple[str, ...]:
    """A stand-in child that writes ``payload`` as its output and exits 0 (hostile output)."""
    script = f"import sys; a=sys.argv; open(a[a.index('--out')+1],'w').write({payload!r})"
    return (sys.executable, "-I", "-c", script)


BILLION_LAUGHS = (
    b'<?xml version="1.0"?>\n<!DOCTYPE lolz [\n <!ENTITY lol "lol">\n'
    + b"".join(
        b' <!ENTITY lol%d "%s">\n' % (i, (b"&lol%d;" % (i - 1) if i > 1 else b"&lol;") * 10)
        for i in range(1, 10)
    )
    + b"]>\n<lolz>&lol9;</lolz>\n"
)
XXE = b'<?xml version="1.0"?>\n<!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/passwd">]>\n<r>&x;</r>\n'


@dataclass(frozen=True)
class Item:
    name: str
    build: Callable[[], bytes]
    content_type: str
    stage: str  # scan | parse
    reason: str
    limits: ParserLimits | None = None
    parser_command: tuple[str, ...] | None = None
    status: str = "rejected"  # rejected | failed (a processing failure, e.g. object_changed)
    # Replaces the quarantine object after the scan stage (time-of-check/time-of-use).
    swap_after_scan: Callable[[], bytes] | None = None
    # Extends the stored object to this size as a sparse file (fast, no large buffers).
    sparse_size: int | None = None
    # Replaces the intermediate object between the parse and DLP stages.
    swap_intermediate: Callable[[], bytes] | None = None


def corpus() -> list[Item]:
    text = b"control evidence: firewall rule review completed\n"
    return [
        # Malware (EICAR) in every carrier: stopped at the scan stage.
        Item("eicar_plain", eicar, "text/plain", "scan", codes.MALWARE_DETECTED),
        Item(
            "eicar_in_zip",
            lambda: zip_of([("readme.txt", eicar())]),
            "application/zip",
            "scan",
            codes.MALWARE_DETECTED,
        ),
        Item(
            "eicar_nested_zip",
            lambda: zip_of([("inner.zip", zip_of([("readme.txt", eicar())]))]),
            "application/zip",
            "scan",
            codes.MALWARE_DETECTED,
        ),
        Item("eicar_renamed_json", eicar, "application/json", "scan", codes.MALWARE_DETECTED),
        Item("eicar_renamed_csv", eicar, "text/csv", "scan", codes.MALWARE_DETECTED),
        # Oversize: rejected before streaming to the scanner.
        # Over the pipeline's capacity: refused unread (failed, not a content verdict).
        Item(
            "oversize",
            lambda: b"a",
            "text/plain",
            "scan",
            codes.TOO_LARGE,
            status="failed",
            sparse_size=SCAN_MAX_BYTES + 1,  # 209,715,201 bytes: one over the upload limit
        ),
        # Archive bombs and limits.
        Item("zip_bomb_ratio", ratio_bomb, "application/zip", "parse", codes.COMPRESSION_RATIO),
        Item("zip_bomb_total_size", total_size_bomb, "application/zip", "parse", codes.ARCHIVE_TOO_LARGE),
        Item(
            "archive_depth_3",
            lambda: zip_of([("l2.zip", zip_of([("l3.zip", zip_of([("a.txt", text)]))]))]),
            "application/zip",
            "parse",
            codes.ARCHIVE_TOO_DEEP,
        ),
        Item(
            "archive_1001_entries",
            lambda: zip_of([(f"f{i:04d}.txt", text) for i in range(1001)]),
            "application/zip",
            "parse",
            codes.TOO_MANY_ENTRIES,
        ),
        Item(
            "path_traversal",
            lambda: zip_of([("../evil.txt", text)]),
            "application/zip",
            "parse",
            codes.UNSAFE_PATH,
        ),
        Item(
            "path_traversal_nested",
            lambda: zip_of([("docs/../../evil.txt", text)]),
            "application/zip",
            "parse",
            codes.UNSAFE_PATH,
        ),
        Item(
            "absolute_path",
            lambda: zip_of([("/etc/evil.txt", text)]),
            "application/zip",
            "parse",
            codes.UNSAFE_PATH,
        ),
        Item(
            "windows_path",
            lambda: zip_of([("C:\\evil.txt", text)]),
            "application/zip",
            "parse",
            codes.UNSAFE_PATH,
        ),
        Item("symlink_entry", symlink_zip, "application/zip", "parse", codes.UNSAFE_PATH),
        # Polyglots and type mismatches.
        Item(
            "polyglot_text_with_zip",
            lambda: text + zip_of([("a.txt", text)]),
            "text/plain",
            "parse",
            codes.POLYGLOT,
        ),
        Item(
            "polyglot_gif_zip",
            lambda: b"GIF89a\x01\x00\x01\x00" + zip_of([("a.txt", text)]),
            "application/zip",
            "scan",
            codes.SCAN_HEURISTIC,
        ),
        Item(
            "zip_with_trailing_data",
            lambda: zip_of([("a.txt", text)]) + text,
            "application/zip",
            "parse",
            codes.POLYGLOT,
        ),
        Item(
            "png_as_csv",
            lambda: b"\x89PNG\r\n\x1a\n" + b"\x00" * 32,
            "text/csv",
            "scan",
            codes.SCAN_HEURISTIC,
        ),
        Item("pdf_as_text", lambda: b"%PDF-1.7\n%synthetic\n", "text/plain", "parse", codes.TYPE_MISMATCH),
        Item("text_as_zip", lambda: text, "application/zip", "parse", codes.TYPE_MISMATCH),
        Item(
            "elf_inside_zip_as_csv",
            lambda: zip_of([("data.csv", b"\x7fELF\x02\x01\x01" + b"\x00" * 64)]),
            "application/zip",
            "scan",
            codes.SCAN_HEURISTIC,
        ),
        Item(
            "unsupported_entry_in_zip",
            lambda: zip_of([("tool.exe", b"synthetic")]),
            "application/zip",
            "parse",
            codes.UNSUPPORTED_TYPE,
        ),
        Item(
            "pdf_declared",
            lambda: b"%PDF-1.7\n%synthetic\n",
            "application/pdf",
            "parse",
            codes.UNSUPPORTED_TYPE,
        ),
        # Amplification and nesting.
        Item("xml_billion_laughs", lambda: BILLION_LAUGHS, "application/xml", "parse", codes.XML_DOCTYPE),
        Item("xml_external_entity", lambda: XXE, "text/xml", "parse", codes.XML_DOCTYPE),
        Item(
            "json_deep_nesting",
            lambda: b"[" * 100_000 + b"]" * 100_000,
            "application/json",
            "parse",
            codes.JSON_TOO_DEEP,
        ),
        # Malformed text and binary posing as text.
        Item(
            "malformed_csv", lambda: b'id,note\n1,"unterminated\n', "text/csv", "parse", codes.MALFORMED_CSV
        ),
        Item("binary_as_text", binary_noise, "text/plain", "parse", codes.BINARY_CONTENT),
        Item(
            "invalid_utf8_as_csv",
            lambda: b"id,name\n1,\xff\xfe\xfd\n",
            "text/csv",
            "parse",
            codes.BINARY_CONTENT,
        ),
        # Parser crash and timeout (sandbox handling).
        Item(
            "parser_timeout_hanging_child",
            lambda: text,
            "text/plain",
            "parse",
            codes.PARSE_TIMEOUT,
            limits=ParserLimits(wall_seconds=1.0),
            parser_command=(sys.executable, "-I", "-c", "import time; time.sleep(120)"),
        ),
        Item(
            "parser_memory_limit",
            floats_json,
            "application/json",
            "parse",
            codes.PARSE_RESOURCE_LIMIT,
            limits=ParserLimits(memory_bytes=160 * MIB, wall_seconds=120.0),
        ),
        Item(
            "hostile_child_forged_document",
            lambda: text,
            "text/plain",
            "parse",
            codes.PARSE_OUTPUT_INVALID,
            parser_command=_writes_output('{"document":{"format":"text","units":[],"extra":1}}'),
        ),
        Item(
            "hostile_child_forged_reason",
            lambda: text,
            "text/plain",
            "parse",
            codes.PARSE_OUTPUT_INVALID,
            parser_command=_writes_output('{"rejected":"accepted"}'),
        ),
        # Archive structure attacks.
        Item("overlapping_entries", overlapping_zip, "application/zip", "parse", codes.OVERLAPPING_ENTRIES),
        Item("encrypted_entry", encrypted_zip, "application/zip", "scan", codes.ENCRYPTED_CONTENT),
        Item("duplicate_entry", duplicate_zip, "application/zip", "parse", codes.DUPLICATE_ENTRY),
        # clamd's own limits (pinned clamd.conf, AlertExceedsMax): reported, never passed.
        Item(
            "clamd_max_recursion",
            lambda: nested_zip(12),
            "application/zip",
            "scan",
            codes.SCAN_LIMIT_EXCEEDED,
        ),
        Item(
            "clamd_max_files",
            lambda: zip_of([(f"f{i:04d}.txt", b"t%d" % i) for i in range(2100)]),
            "application/zip",
            "scan",
            codes.SCAN_LIMIT_EXCEEDED,
        ),
        # Field and number limits.
        Item(
            "csv_oversized_field",
            lambda: b"id,note\n1," + b"n" * (2 * MIB) + b"\n",
            "text/csv",
            "parse",
            codes.MALFORMED_CSV,
        ),
        Item(
            "json_huge_integer",
            lambda: b"[" + b"9" * 10_000 + b"]",
            "application/json",
            "parse",
            codes.MALFORMED_JSON,
        ),
        Item(
            "json_infinite_float", lambda: b'{"v": 1e999}', "application/json", "parse", codes.MALFORMED_JSON
        ),
        # Time-of-check/time-of-use: the quarantine object is swapped after a clean scan.
        Item(
            "swap_after_scan",
            lambda: text,
            "text/plain",
            "parse",
            codes.OBJECT_CHANGED,
            status="failed",
            swap_after_scan=eicar,
        ),
        # The intermediate object is replaced between parse and DLP (a parser-output substitution).
        Item(
            "swap_intermediate",
            lambda: text,
            "text/plain",
            "dlp",
            codes.OBJECT_CHANGED,
            status="failed",
            swap_intermediate=substituted_intermediate,
        ),
        Item(
            "parser_crash",
            lambda: text,
            "text/plain",
            "parse",
            codes.PARSE_CRASHED,
            parser_command=(sys.executable, "-I", "-c", "import os; os.abort()"),
        ),
    ]
