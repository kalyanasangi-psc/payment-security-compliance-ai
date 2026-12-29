"""Sandboxed parser for evidence files (ADR-0010 stage 3; gate #28).

Two halves:

* :func:`parse_bytes` turns untrusted bytes into a document ``{"format", "units": [{"name",
  "format", "content"}]}``. It only ever runs in the child process started by
  :func:`run_sandboxed` (``python -I -m psc_evidence.pipeline.parser``).
* :func:`run_sandboxed` starts that child with CPU, memory, file-size and open-file limits, no
  network (sockets, subprocesses and native loading are refused by an audit hook), a wall-clock
  timeout, and an empty working directory under a dedicated pipeline temp root. Images the child
  exported for OCR are then checked and read by Tesseract from the parent (:mod:`.ocr`), never
  from the child.

**The local runner is for development and tests only.** An audit hook and rlimits in a child of
the same user are not an isolation boundary: release gate #28's isolation sign-off depends on the
parser task (:mod:`.parser_task`: Fargate, no egress, no role, no database credentials). Memory: Linux
enforces RLIMIT_AS (failure to set it is fatal there); macOS refuses RLIMIT_AS, so a watchdog
thread polls peak RSS every 10 ms and exits the child once it passes the limit. The watchdog
cannot pre-empt a single large allocation made inside C code; it only bounds what is then
touched, so on macOS memory is limited after the fact, not prevented.

Supported: txt, log, yaml (as text), csv, json, xml, zip of those (depth <= 2), PDF (pypdf,
:mod:`.pdf`), DOCX/XLSX/PPTX (standard library, :mod:`.ooxml`) and PNG/JPEG/TIFF (OCR). Units
are only ever ``text``, ``csv``, ``json`` or ``xml``. Legacy binary Office (OLE) and
macro-enabled files are refused.
"""

from __future__ import annotations

import contextlib
import csv
import errno
import io
import json
import math
import os
import re
import shutil
import signal
import stat
import struct
import subprocess  # noqa: S404 - the parser child is started with a fixed argument list
import sys
import tempfile
import threading
import time
import zipfile
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any, NoReturn
from xml.parsers import expat

from psc_evidence.pipeline import images, scans, workfiles
from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.images import ImageInfo
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import (
    EXPORT_DIR,
    EXPORT_NAME,
    OCR_TOOL,
    OcrImage,
    OcrRejectedError,
    Tesseract,
    recognise_all,
)

PARSER_TOOL = "psc-parser"
PARSER_TOOL_VERSION = "1.3.0"  # M6: reports of scanners are reduced to their findings
PARSER_VERSION = f"{PARSER_TOOL}-{PARSER_TOOL_VERSION}"
ENVELOPE_START = b'{"document":'
ENVELOPE_END = f',"parserVersion":"{PARSER_VERSION}"}}'.encode()

# Declared content types (Core's upload record / object metadata) and archive entry extensions.
KIND_BY_TYPE: dict[str, str] = {
    "text/plain": "text",
    "text/x-log": "text",
    "application/yaml": "text",
    "application/x-yaml": "text",
    "text/yaml": "text",
    "text/x-yaml": "text",
    "text/csv": "csv",
    "application/csv": "csv",
    "application/json": "json",
    "application/xml": "xml",
    "text/xml": "xml",
    "application/zip": "zip",
    "application/x-zip-compressed": "zip",
    "application/pdf": "pdf",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": "docx",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": "xlsx",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": "pptx",
    "image/png": "png",
    "image/jpeg": "jpeg",
    "image/tiff": "tiff",
}
KIND_BY_EXTENSION: dict[str, str] = {
    ".txt": "text",
    ".log": "text",
    ".yaml": "text",
    ".yml": "text",
    ".csv": "csv",
    ".json": "json",
    ".xml": "xml",
    ".zip": "zip",
    ".pdf": "pdf",
    ".docx": "docx",
    ".xlsx": "xlsx",
    ".pptx": "pptx",
    ".png": "png",
    ".jpg": "jpeg",
    ".jpeg": "jpeg",
    ".tif": "tiff",
    ".tiff": "tiff",
}
UNIT_FORMATS = frozenset({"text", "csv", "json", "xml"})
OOXML_KINDS = frozenset({"docx", "xlsx", "pptx"})
IMAGE_KINDS = frozenset({"png", "jpeg", "tiff"})
DOCUMENT_KINDS = OOXML_KINDS | {"pdf"}  # parsed with ParserLimits.document_memory_bytes
# zip may hold documents too: it gets the document memory limit as well.
_LARGE_MEMORY_KINDS = DOCUMENT_KINDS | {"zip"}
DOCUMENT_FORMATS = UNIT_FORMATS | {"zip", "pdf", "image"} | OOXML_KINDS

OLE_MAGIC = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1"
# Signatures that must never start a text file (a renamed binary or document).
_BINARY_MAGIC: tuple[bytes, ...] = (
    b"PK\x03\x04",
    b"PK\x05\x06",
    b"PK\x07\x08",
    OLE_MAGIC,  # legacy Office
    b"\x7fELF",
    b"\x1f\x8b",  # gzip
    b"\x89PNG",
    b"\xff\xd8\xff",  # JPEG
    b"GIF87a",
    b"GIF89a",
    b"7z\xbc\xaf\x27\x1c",
    b"Rar!\x1a\x07",
    b"\xca\xfe\xba\xbe",
    b"\xcf\xfa\xed\xfe",
    b"\xce\xfa\xed\xfe",
    b"\xfd7zXZ\x00",
    b"{\\rtf",
    b"%!PS",
    b"\x00asm",
    b"II*\x00",  # TIFF
    b"MM\x00*",
)
_ZIP_MARKERS = (b"PK\x03\x04", b"PK\x05\x06", b"PK\x01\x02")
_CONTROL = re.compile(r"[\x00-\x08\x0b\x0e-\x1f\x7f]")
_JSON_STRING = re.compile(r'"[^"\\]*(?:\\.[^"\\]*)*"', re.DOTALL)
_JSON_BRACKET = re.compile(r"[\[\]{}]")
_DRIVE = re.compile(r"^[A-Za-z]:")
_EOCD = b"PK\x05\x06"
_EOCD_SIZE = 22
_LOCAL_HEADER = b"PK\x03\x04"
_DATA_DESCRIPTOR = b"PK\x07\x08"
_READ_CHUNK = 64 * 1024
_WORKDIR_PREFIX = "psc-parse-"
_OUTPUT = "out.json"

EXIT_RESOURCE = 3
_BLOCKED_EVENTS = (
    "socket.",
    "subprocess.",
    "os.system",
    "os.exec",
    "os.posix_spawn",
    "os.spawn",
    "os.fork",
    "os.forkpty",
    "ctypes.",
    "_ctypes.",
    "webbrowser.",
    "urllib.Request",
)


class ParseRejectedError(Exception):
    """Content rejected by a parser limit or check; ``reason`` is a machine code."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


def _reject(reason: str) -> NoReturn:
    raise ParseRejectedError(reason)


reject = _reject  # for the document modules (pdf, ooxml)


# ---------- Parsing (child process only) ----------


def kind_of(content_type: str) -> str:
    kind = KIND_BY_TYPE.get(content_type.strip().lower())
    if kind is None:
        _reject(codes.UNSUPPORTED_TYPE)
    return kind


@dataclass
class _Budget:
    """Totals across all nesting levels of one upload."""

    entries: int = 0
    uncompressed: int = 0
    decoded: int = 0  # PDF stream bytes decoded by pypdf
    resolved: int = 0  # XLSX shared-string bytes resolved into cells


_EXPORT_EXTENSION = {"png": "png", "jpeg": "jpg", "tiff": "tif", "pnm": "pnm"}


COVERAGE_UNIT = "coverage:unread"


@dataclass(frozen=True, slots=True)
class _Deferred:
    unit: str
    data: bytes
    coverage: str  # the coverage:unread unit that lists it if it is not read
    label: str  # how the coverage line names it


@dataclass
class Context:
    """One parse: its limits, totals across nesting levels and the images exported for OCR.

    ``export_dir`` is where the child writes those images (its work directory); without one
    (tests calling :func:`parse_bytes` directly) images are checked and listed, not written.

    Supplementary images (1.5d: PDF images on pages with a text layer, inline and annotation
    appearance images) are deferred until the whole upload is parsed, so they never take the
    OCR budget from a scanned page; one that no longer fits is listed in its ``coverage:unread``
    unit instead of refusing the upload."""

    limits: ParserLimits
    budget: _Budget = field(default_factory=_Budget)
    images: list[dict[str, str]] = field(default_factory=list)
    export_dir: Path | None = None
    image_pixels: int = 0
    image_bytes: int = 0
    deferred: list[_Deferred] = field(default_factory=list)
    deferred_bytes: int = 0
    late_unread: list[tuple[str, str]] = field(default_factory=list)  # (coverage unit, line)

    def add_image(self, unit: str, data: bytes) -> None:
        """Checks an image from its header only and exports it for OCR as ``unit``."""
        info = self._fits(data, strict=True)
        assert info is not None  # noqa: S101 - strict checks reject instead of returning None
        self._export(unit, data, info, None)

    def defer_image(self, unit: str, data: bytes, coverage: str, label: str) -> None:
        """A supplementary image, exported after the upload is parsed if it still fits."""
        if self.deferred_bytes + len(data) > self.limits.ocr_max_total_bytes:
            self.unread(coverage, f"{label} (ocr budget)")
            return
        self.deferred_bytes += len(data)
        self.deferred.append(_Deferred(unit, data, coverage, label))

    def unread(self, coverage: str, line: str) -> None:
        self.late_unread.append((coverage, f"pdf image not read: {line}"))

    def flush_deferred(self, units: int) -> None:
        """Exports the deferred images that fit the remaining budgets (``units`` units so far)."""
        deferred, self.deferred = self.deferred, []
        for item in deferred:
            info = self._fits(item.data, strict=False)
            if info is None or units + len(self.images) + 1 > self.limits.max_units:
                self.unread(item.coverage, f"{item.label} (ocr budget)")
                continue
            self._export(item.unit, item.data, info, item.coverage)

    def _fits(self, data: bytes, *, strict: bool) -> ImageInfo | None:
        limits = self.limits
        info = images.read(data)
        if info is None:
            if strict:
                _reject(codes.OCR_FAILED)  # unknown format or an incomplete header: cannot be read
            return None
        reason = None
        if len(data) > limits.image_max_bytes or info.largest > limits.image_max_pixels:
            reason = codes.IMAGE_TOO_LARGE
        elif (
            self.image_pixels + info.pixels > limits.ocr_max_total_pixels
            or self.image_bytes + len(data) > limits.ocr_max_total_bytes
        ):
            reason = codes.IMAGE_TOO_LARGE
        elif len(self.images) >= limits.ocr_max_images:
            reason = codes.OCR_FAILED  # the per-document OCR budget
        if reason is not None:
            if strict:
                _reject(reason)
            return None
        return info

    def _export(self, unit: str, data: bytes, info: ImageInfo, coverage: str | None) -> None:
        self.image_pixels += info.pixels
        self.image_bytes += len(data)
        name = f"img-{len(self.images) + 1:04d}.{_EXPORT_EXTENSION[info.kind]}"
        if self.export_dir is not None:
            self.export_dir.mkdir(mode=0o700, exist_ok=True)
            flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
            with os.fdopen(os.open(self.export_dir / name, flags, 0o600), "wb") as out:
                out.write(data)
        item = {"file": name, "unit": unit}
        if coverage is not None:
            item["coverage"] = coverage
        self.images.append(item)


def add_unread(units: list[dict[str, Any]], lines: list[tuple[str, str]]) -> None:
    """Appends ``(coverage unit, line)`` lines to those text units, creating any that is missing."""
    for coverage, line in lines:
        unit = next((u for u in units if u["name"] == coverage and u["format"] == "text"), None)
        if unit is None:
            units.append({"name": coverage, "format": "text", "content": line})
        else:
            unit["content"] = f"{unit['content']}\n{line}"


def parse_bytes(
    data: bytes, content_type: str, limits: ParserLimits, context: Context | None = None
) -> dict[str, Any]:
    """Parse ``data`` declared as ``content_type``; raises :class:`ParseRejectedError`."""
    if len(data) > limits.max_input_bytes:
        _reject(codes.TOO_LARGE)
    kind = kind_of(content_type)
    ctx = context or Context(limits)
    units = units_of(kind, data, ctx, 1, "")
    if scans.count(units) > scans.MAX_REPORTS:
        _reject(codes.TOO_LARGE)  # never a part of the reports without saying so
    ctx.flush_deferred(len(units) + len({c for c, _ in ctx.late_unread}))
    add_unread(units, ctx.late_unread)
    if len(units) + len(ctx.images) > limits.max_units:
        _reject(codes.TOO_MANY_ENTRIES)
    return {"format": "image" if kind in IMAGE_KINDS else kind, "units": units}


def join(parent: str, child: str) -> str:
    """The unit name of ``child`` inside the container named ``parent`` ("" at the top)."""
    return f"{parent}/{child}" if parent else child


def units_of(kind: str, data: bytes, ctx: Context, depth: int, name: str) -> list[dict[str, Any]]:
    """Units of one item of ``kind`` named ``name``. Containers (zip, PDF, OOXML) are at
    nesting ``depth`` (the upload itself is 1); their children are named ``name/child``."""
    if kind == "zip":
        return _zip(data, ctx, depth, name)
    if kind == "pdf":
        from psc_evidence.pipeline import pdf  # noqa: PLC0415 - pypdf only where needed

        return pdf.parse(data, ctx, depth, name)
    if kind in OOXML_KINDS:
        from psc_evidence.pipeline import ooxml  # noqa: PLC0415

        return ooxml.parse(data, kind, ctx, depth, name)
    if kind in IMAGE_KINDS:
        if images.kind_of(data) != kind:
            _reject(codes.TYPE_MISMATCH)
        ctx.add_image(f"ocr:{name or 'image'}", data)
        return []
    return [{"name": name, "format": kind, "content": _content(kind, data, ctx.limits)}]


def _content(kind: str, data: bytes, limits: ParserLimits) -> object:
    text = _text(data)
    if kind == "csv":
        return _csv(text, limits)
    if kind == "json":
        return scans.reduce(_json(text, limits))
    if kind == "xml":
        return _xml(data, limits)
    return text


def _text(data: bytes) -> str:
    """Decoded UTF-8 text, after sniffing: no binary signature, no embedded archive, no controls."""
    body = data[3:] if data.startswith(b"\xef\xbb\xbf") else data
    if any(body.startswith(magic) for magic in _BINARY_MAGIC):
        _reject(codes.TYPE_MISMATCH)
    if b"%PDF-" in body[:1024]:  # PDF readers accept the header anywhere in the first 1 KiB
        _reject(codes.TYPE_MISMATCH if body.startswith(b"%PDF-") else codes.POLYGLOT)
    if any(marker in body for marker in _ZIP_MARKERS):
        _reject(codes.POLYGLOT)  # text with an archive inside or appended
    try:
        text = body.decode("utf-8")
    except UnicodeDecodeError:
        _reject(codes.BINARY_CONTENT)
    if _CONTROL.search(text):
        _reject(codes.BINARY_CONTENT)
    return text


def _csv(text: str, limits: ParserLimits) -> list[list[str]]:
    csv.field_size_limit(limits.csv_max_field)
    rows: list[list[str]] = []
    try:
        for row in csv.reader(io.StringIO(text, newline=""), strict=True):
            if len(row) > limits.csv_max_columns:
                _reject(codes.MALFORMED_CSV)
            rows.append(row)
    except csv.Error:
        _reject(codes.MALFORMED_CSV)
    return rows


def _json(text: str, limits: ParserLimits) -> object:
    # Depth first, on the raw text with strings removed: json.loads must never recurse deeply.
    depth = 0
    for match in _JSON_BRACKET.finditer(_JSON_STRING.sub("", text)):
        if match.group() in "[{":
            depth += 1
            if depth > limits.json_max_depth:
                _reject(codes.JSON_TOO_DEEP)
        else:
            depth -= 1

    def no_constants(name: str) -> NoReturn:
        _reject(codes.MALFORMED_JSON)

    try:
        return json.loads(text, parse_constant=no_constants, parse_float=_finite)
    except RecursionError:
        _reject(codes.JSON_TOO_DEEP)
    except ValueError:  # includes JSONDecodeError and the integer-digits limit
        _reject(codes.MALFORMED_JSON)


def xml_events(
    data: bytes,
    *,
    start: Callable[[str, dict[str, str]], None],
    end: Callable[[str], None],
    chars: Callable[[str], None],
    max_depth: int,
    max_elements: int,
    namespaces: bool = False,
) -> None:
    """Runs expat over ``data`` with the hardening every XML input gets: DOCTYPE, entity and
    notation declarations and external entities are refused outright (xml_doctype), which
    removes entity amplification (billion laughs, quadratic blow-up) and XXE; depth and element
    count are limited. With ``namespaces`` names are ``"<uri>}<local>"`` (so a renamed prefix
    cannot hide an element)."""
    parser = expat.ParserCreate(namespace_separator="}") if namespaces else expat.ParserCreate()
    parser.SetParamEntityParsing(expat.XML_PARAM_ENTITY_PARSING_NEVER)
    parser.buffer_text = True
    depth = 0
    elements = 0

    def refuse(*_args: object) -> NoReturn:
        _reject(codes.XML_DOCTYPE)

    def on_start(name: str, attrs: dict[str, str]) -> None:
        nonlocal depth, elements
        elements += 1
        if elements > max_elements:
            _reject(codes.XML_TOO_MANY_ELEMENTS)
        if depth >= max_depth:
            _reject(codes.XML_TOO_DEEP)
        depth += 1
        start(name, attrs)

    def on_end(name: str) -> None:
        nonlocal depth
        depth -= 1
        end(name)

    parser.StartDoctypeDeclHandler = refuse
    parser.EntityDeclHandler = refuse
    parser.UnparsedEntityDeclHandler = refuse
    parser.NotationDeclHandler = refuse
    parser.ExternalEntityRefHandler = refuse
    parser.StartElementHandler = on_start
    parser.EndElementHandler = on_end
    parser.CharacterDataHandler = chars
    try:
        parser.Parse(data, True)
    except expat.ExpatError:
        _reject(codes.MALFORMED_XML)
    except RecursionError:
        _reject(codes.XML_TOO_DEEP)


def _xml(data: bytes, limits: ParserLimits) -> list[dict[str, str]]:
    """XML as ``[{"a/b/c": text}, {"a/b/@attr": value}]`` (flat, so DLP keeps element names as
    context), parsed by :func:`xml_events`."""
    out: list[dict[str, str]] = []
    stack: list[str] = []
    texts: list[list[str]] = []

    def start(name: str, attrs: dict[str, str]) -> None:
        stack.append(name)
        path = "/".join(stack)
        out.extend({f"{path}/@{key}": value} for key, value in attrs.items())
        texts.append([])

    def end(_name: str) -> None:
        value = "".join(texts.pop()).strip()
        if value:
            out.append({"/".join(stack): value})
        stack.pop()

    def chars(value: str) -> None:
        if texts:
            texts[-1].append(value)

    xml_events(
        data,
        start=start,
        end=end,
        chars=chars,
        max_depth=limits.xml_max_depth,
        max_elements=limits.xml_max_elements,
    )
    return out


parse_xml = _xml  # for the document modules (XFA, XMP)


def clean_text(text: str) -> str:
    """Extracted text made safe for the JSON output and DLP: control characters become spaces
    and lone surrogates (which UTF-8 cannot encode) become '?'."""
    return _CONTROL.sub(" ", text.encode("utf-8", "replace").decode("utf-8"))


TRUNCATED = "[truncated]"


def truncate(text: str, limit: int) -> str:
    """``text`` cut to at most ``limit`` characters (plus a fixed marker) without splitting a
    token: the cut moves back to the previous non-alphanumeric character, then drops the whole
    trailing run of non-letters (digits, punctuation, underscores, dashes of any kind, whitespace),
    so a card number straddling the limit is never left as a fragment DLP would not recognise
    (review 1.5c-2a M2, N3). The result ends with a letter, or is just the marker."""
    if len(text) <= limit:
        return text
    end = limit
    while end > 0 and text[end - 1].isalnum():
        end -= 1
    while end > 0 and not text[end - 1].isalpha():
        end -= 1
    return f"{text[:end]} {TRUNCATED}" if end else TRUNCATED


def _finite(text: str) -> float:
    value = float(text)
    if not math.isfinite(value):  # 1e999 parses as infinity
        _reject(codes.MALFORMED_JSON)
    return value


def _strict_constant(_name: str) -> NoReturn:
    raise ValueError("non-finite number")


def dumps(value: object) -> bytes:
    """Canonical JSON (sorted keys, no NaN or infinity) as UTF-8."""
    return json.dumps(
        value, ensure_ascii=False, separators=(",", ":"), sort_keys=True, allow_nan=False
    ).encode("utf-8")


def loads(data: bytes) -> object:
    """JSON that refuses NaN, infinity and non-finite floats."""
    return json.loads(data, parse_constant=_strict_constant, parse_float=_strict_float)


def _strict_float(text: str) -> float:
    value = float(text)
    if not math.isfinite(value):
        raise ValueError("non-finite number")
    return value


# ---------- Archives ----------


def safe_name(raw: str) -> bool:
    if not raw or len(raw) > 255 or "\\" in raw or raw.startswith("/") or _DRIVE.match(raw):
        return False
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in raw):
        return False
    return all(part not in ("", ".", "..") for part in raw.rstrip("/").split("/"))


def _eocd(data: bytes) -> tuple[int, int, int, int]:
    """(eocd offset, total entries, central directory size, central directory offset). The EOCD
    must end the file exactly (with its comment): anything after it is a polyglot."""
    position = data.rfind(_EOCD, max(0, len(data) - _EOCD_SIZE - 0xFFFF))
    if position < 0 or len(data) - position < _EOCD_SIZE:
        _reject(codes.MALFORMED_ARCHIVE)
    disk, cd_disk, n_disk, n_total, cd_size, cd_offset, comment = struct.unpack(
        "<HHHHIIH", data[position + 4 : position + _EOCD_SIZE]
    )
    if position + _EOCD_SIZE + comment != len(data):
        _reject(codes.POLYGLOT)
    if n_total == 0xFFFF or cd_offset == 0xFFFFFFFF or cd_size == 0xFFFFFFFF:
        _reject(codes.MALFORMED_ARCHIVE)  # ZIP64 is not needed below the 100 MB limit
    if disk or cd_disk or n_disk != n_total or cd_offset + cd_size != position:
        _reject(codes.MALFORMED_ARCHIVE)
    return position, n_total, cd_size, cd_offset


def _entry_end(data: bytes, info: zipfile.ZipInfo) -> int:
    """Offset just after the entry's local header, data and data descriptor."""
    start = info.header_offset
    header = data[start : start + 30]
    if len(header) < 30 or not header.startswith(_LOCAL_HEADER):
        _reject(codes.MALFORMED_ARCHIVE)
    name_len, extra_len = struct.unpack("<HH", header[26:30])
    end = int(start + 30 + name_len + extra_len + info.compress_size)
    if info.flag_bits & 0x08:
        end += 16 if data[end : end + 4] == _DATA_DESCRIPTOR else 12
    return end


def open_zip(
    data: bytes, limits: ParserLimits, depth: int, budget: _Budget
) -> tuple[zipfile.ZipFile, list[zipfile.ZipInfo]]:
    """The archive and its entries, after every structural check (layout, names, flags,
    compression, declared sizes) and counted against the upload's entry and size budget. Also
    used for OOXML packages."""
    if depth > limits.archive_max_depth:
        _reject(codes.ARCHIVE_TOO_DEEP)
    if not data.startswith(_LOCAL_HEADER):
        _reject(codes.POLYGLOT if _EOCD in data else codes.TYPE_MISMATCH)
    eocd, n_total, _cd_size, cd_offset = _eocd(data)
    if budget.entries + n_total > limits.archive_max_entries:
        _reject(codes.TOO_MANY_ENTRIES)
    try:
        archive = zipfile.ZipFile(io.BytesIO(data))
        infos = archive.infolist()
    except (zipfile.BadZipFile, ValueError, NotImplementedError, EOFError):
        _reject(codes.MALFORMED_ARCHIVE)
    if len(infos) != n_total or not infos:
        _reject(codes.MALFORMED_ARCHIVE)
    budget.entries += len(infos)

    # Layout: entries back to back from offset 0 to the central directory, no gaps or overlaps
    # (overlapping entries are the non-recursive zip bomb; gaps hide a second file).
    ordered = sorted(infos, key=lambda i: i.header_offset)
    if ordered[0].header_offset != 0:
        _reject(codes.POLYGLOT)
    for current, following in zip(ordered, [*ordered[1:], None], strict=True):
        end = _entry_end(data, current)
        boundary = following.header_offset if following is not None else cd_offset
        if end > boundary:
            _reject(codes.OVERLAPPING_ENTRIES)
        if end < boundary:
            _reject(codes.POLYGLOT)

    names: set[str] = set()
    declared = 0
    for info in infos:
        raw = info.orig_filename
        if not safe_name(raw) or ((info.external_attr >> 16) & 0o170000) == 0o120000:
            _reject(codes.UNSAFE_PATH)
        if raw in names:
            _reject(codes.DUPLICATE_ENTRY)
        names.add(raw)
        if info.flag_bits & 0x01:
            _reject(codes.ENCRYPTED_ARCHIVE)
        if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
            _reject(codes.UNSUPPORTED_COMPRESSION)
        if info.file_size > limits.archive_max_ratio * max(info.compress_size, 1):
            _reject(codes.COMPRESSION_RATIO)
        declared += info.file_size
    if budget.uncompressed + declared > limits.archive_max_uncompressed:
        _reject(codes.ARCHIVE_TOO_LARGE)
    if declared > limits.archive_max_ratio * max(eocd, 1):
        _reject(codes.COMPRESSION_RATIO)

    return archive, infos


def _zip(data: bytes, ctx: Context, depth: int, name: str) -> list[dict[str, Any]]:
    archive, infos = open_zip(data, ctx.limits, depth, ctx.budget)
    units: list[dict[str, Any]] = []
    for info in infos:
        if info.is_dir():
            continue
        entry = info.orig_filename
        kind = KIND_BY_EXTENSION.get(os.path.splitext(entry)[1].lower())
        if kind is None:
            _reject(codes.UNSUPPORTED_TYPE)
        content = read_entry(archive, info, ctx.limits, ctx.budget)
        units.extend(units_of(kind, content, ctx, depth + 1, join(name, entry)))
    return units


def read_entry(
    archive: zipfile.ZipFile, info: zipfile.ZipInfo, limits: ParserLimits, budget: _Budget
) -> bytes:
    """The entry's bytes, counted as they are inflated (header sizes are not trusted)."""
    chunks: list[bytes] = []
    size = 0
    try:
        with archive.open(info) as stream:
            while chunk := stream.read(_READ_CHUNK):
                size += len(chunk)
                budget.uncompressed += len(chunk)
                if size > info.file_size or budget.uncompressed > limits.archive_max_uncompressed:
                    _reject(codes.ARCHIVE_TOO_LARGE)
                chunks.append(chunk)
    except (zipfile.BadZipFile, ValueError, NotImplementedError, EOFError, RuntimeError):
        _reject(codes.MALFORMED_ARCHIVE)
    return b"".join(chunks)


# ---------- Document shape (checked by the parent and again by the DLP stage) ----------


def validate_document(doc: object, max_units: int = ParserLimits().max_units) -> dict[str, Any]:
    """The parser output, checked for shape; raises ValueError otherwise."""
    if not isinstance(doc, dict) or set(doc) != {"format", "units"}:
        raise ValueError("document shape")
    if doc["format"] not in DOCUMENT_FORMATS or not isinstance(doc["units"], list):
        raise ValueError("document format")
    if len(doc["units"]) > max_units:
        raise ValueError("too many units")
    for unit in doc["units"]:
        if not isinstance(unit, dict) or set(unit) != {"name", "format", "content"}:
            raise ValueError("unit shape")
        fmt, content = unit["format"], unit["content"]
        if not isinstance(unit["name"], str) or fmt not in UNIT_FORMATS:
            raise ValueError("unit format")
        if fmt == "text" and not isinstance(content, str):
            raise ValueError("text unit")
        if fmt == "csv" and not (
            isinstance(content, list)
            and all(isinstance(row, list) and all(isinstance(c, str) for c in row) for row in content)
        ):
            raise ValueError("csv unit")
        if fmt == "xml" and not (
            isinstance(content, list)
            and all(
                isinstance(item, dict)
                and len(item) == 1
                and all(isinstance(k, str) and isinstance(v, str) for k, v in item.items())
                for item in content
            )
        ):
            raise ValueError("xml unit")
    return doc


# ---------- Child process ----------


def _deny(event: str, args: tuple[object, ...]) -> None:
    # Another interpreter would not have this hook. Creating one raises no event, importing its module does.
    if event.startswith(_BLOCKED_EVENTS) or (
        event == "import" and str(args[0]).rpartition(".")[2] == "_interpreters"
    ):
        raise PermissionError(f"blocked in the parser sandbox: {event}")


def _set_limit(which: int, soft: int, hard: int | None = None) -> bool:
    import resource

    try:
        resource.setrlimit(which, (soft, soft if hard is None else hard))
    except (ValueError, OSError):
        return False
    return True


def _check_memory(limit: int) -> None:
    """Exits if peak RSS has passed the limit."""
    import resource

    scale = 1 if sys.platform == "darwin" else 1024  # ru_maxrss is bytes on macOS, KiB on Linux
    if resource.getrusage(resource.RUSAGE_SELF).ru_maxrss * scale > limit:
        os._exit(EXIT_RESOURCE)


def _watch_memory(limit: int) -> None:
    """Fallback where RLIMIT_AS is not enforced (macOS)."""
    while True:
        _check_memory(limit)
        time.sleep(0.01)


def harden(limits: ParserLimits, *, require_address_limit: bool | None = None) -> None:
    """Applies the sandbox limits to the current process. Irreversible by design.

    ``require_address_limit`` (default: everywhere but macOS) makes a refused RLIMIT_AS fatal."""
    required = sys.platform != "darwin" if require_address_limit is None else require_address_limit
    import resource

    threading.Thread(target=_watch_memory, args=(limits.memory_bytes,), daemon=True).start()
    ok = _set_limit(resource.RLIMIT_CPU, limits.cpu_seconds, limits.cpu_seconds + 1)
    ok = _set_limit(resource.RLIMIT_FSIZE, limits.output_cap) and ok
    ok = _set_limit(resource.RLIMIT_NOFILE, limits.open_files) and ok
    # RLIMIT_AS is enforced on Linux (the parser task) and must apply there; macOS refuses it,
    # so the watchdog above is the (weaker, development-only) fallback.
    memory = _set_limit(resource.RLIMIT_AS, limits.memory_bytes)
    if not ok or (not memory and required):
        raise RuntimeError("sandbox limits could not be applied")
    sys.addaudithook(_deny)


def _arguments(argv: Sequence[str]) -> dict[str, str]:
    allowed = {"--content-type", "--limits", "--out"}
    if len(argv) != 6 or set(argv[0::2]) != allowed:
        raise SystemExit(2)
    return dict(zip(argv[0::2], argv[1::2], strict=True))


def main(argv: Sequence[str] | None = None) -> int:
    args = _arguments(sys.argv[1:] if argv is None else argv)
    limits = ParserLimits.from_json(json.loads(args["--limits"]))
    harden(limits)
    try:
        data = sys.stdin.buffer.read(limits.max_input_bytes + 1)
        # Images for OCR are written to ./ocr (the work directory); the parent OCRs them.
        context = Context(limits, export_dir=Path(EXPORT_DIR))
        try:
            result: dict[str, Any] = {"document": parse_bytes(data, args["--content-type"], limits, context)}
            if context.images:
                result["ocr"] = context.images
        except ParseRejectedError as e:
            result = {"rejected": e.reason}
        payload = dumps(result)
        _check_memory(limits.memory_bytes)  # on a busy machine the watchdog may not have run in time
        fd = os.open(args["--out"], os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "wb") as out:
            out.write(payload)
    except (MemoryError, RecursionError):
        os._exit(EXIT_RESOURCE)
    except ValueError:  # a non-finite number reached the output: never emitted
        os._exit(1)
    except OSError as e:
        # Python ignores SIGXFSZ: an output past RLIMIT_FSIZE surfaces as EFBIG.
        os._exit(EXIT_RESOURCE if e.errno == errno.EFBIG else 1)
    return 0


# ---------- Parent: run the child ----------


@dataclass(frozen=True, slots=True)
class SandboxResult:
    """The validated document as JSON bytes, or a rejection reason; ``ocr_version`` is the
    Tesseract version when OCR produced units of the document."""

    output: bytes | None
    reason: str | None
    ocr_version: str | None = None


def envelope(output: bytes, ocr_version: str | None) -> bytes:
    """The parse stage's output object: the validated document bytes as the child wrote them, wrapped
    without re-serialising. The bytes depend only on the input and the parser version (no timestamp): a
    repeated parse has the same hash, which Core treats as a replay, not a conflict. When OCR produced
    units, the envelope names the Tesseract version (sorted keys, canonical); the DLP stage records it
    as the "ocr" transformation."""
    ocr = b',"ocr":' + dumps({"tool": OCR_TOOL, "version": ocr_version}) if ocr_version else b""
    return b"".join((ENVELOPE_START, output, ocr, ENVELOPE_END))


@dataclass(frozen=True, slots=True)
class _OcrPending:
    """A valid child document whose exported images still need OCR (in the parent)."""

    document: dict[str, Any]
    images: list[OcrImage]


_RESOURCE_SIGNALS = frozenset(
    {int(signal.SIGXCPU), int(signal.SIGXFSZ), int(signal.SIGKILL)},
)
_CHILD = ("-I", "-m", "psc_evidence.pipeline.parser")


def run_sandboxed(
    data: bytes,
    content_type: str,
    limits: ParserLimits,
    *,
    command: Sequence[str] | None = None,
    work_root: Path | None = None,
    ocr: Tesseract | None = None,
) -> SandboxResult:
    """Parses ``data`` in a child process. Never raises for content: every failure is a reason.

    ``command`` replaces the child's interpreter and module (tests use it to stand in a crashing
    or hostile child); the arguments are appended unchanged. Images the child exported are OCR'd
    here with ``ocr`` after the child has exited (none configured: ``ocr_unavailable``).
    """
    if KIND_BY_TYPE.get(content_type.strip().lower()) in _LARGE_MEMORY_KINDS:
        limits = replace(limits, memory_bytes=max(limits.memory_bytes, limits.document_memory_bytes))
    root_fd = _open_root(work_root or default_work_root())
    try:
        workdir_name = _make_workdir(root_fd)
        # Opened before the child starts: the child is placed in it by descriptor (fchdir) and
        # everything it leaves is read, and finally removed, relative to descriptors.
        workdir_fd = workfiles.open_directory(workdir_name, dir_fd=root_fd)
    except BaseException:
        os.close(root_fd)
        raise
    argv = [*(command or (sys.executable, *_CHILD))]
    argv += ["--content-type", content_type, "--limits", json.dumps(limits.to_json()), "--out", _OUTPUT]
    try:
        process = subprocess.Popen(  # noqa: S603 - fixed argv, no shell
            argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            env={"PATH": os.defpath},
            start_new_session=True,
            close_fds=True,  # after preexec_fn: the child keeps no descriptor of ours
            preexec_fn=lambda: os.fchdir(workdir_fd),  # noqa: PLW1509 - before exec, no allocation
        )
        try:
            process.communicate(input=data, timeout=limits.wall_seconds)
        except subprocess.TimeoutExpired:
            _kill(process)
            return SandboxResult(None, codes.PARSE_TIMEOUT)
        except BaseException:  # this program is being stopped: the child must not outlive it
            _kill(process)
            raise
        outcome = _result(process.returncode, workdir_fd, limits)
        if isinstance(outcome, _OcrPending):
            return _with_ocr(outcome, workdir_fd, limits, ocr)
        return outcome
    finally:
        os.close(workdir_fd)
        shutil.rmtree(workdir_name, dir_fd=root_fd, ignore_errors=True)
        os.close(root_fd)


def default_work_root() -> Path:
    """Raises FileNotFoundError if no temporary directory is writable."""
    return Path(tempfile.gettempdir()) / "psc-pipeline" / "parse"


def _open_root(root: Path) -> int:
    """The pipeline temp root as a descriptor, created 0700 if missing. It must be a real
    directory (not a symlink) of this user with mode 0700; anything else is a configuration error
    (RuntimeError), never a content verdict."""
    root.parent.mkdir(parents=True, exist_ok=True)
    with contextlib.suppress(FileExistsError):
        root.mkdir(mode=0o700)
    info = os.lstat(root)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
        raise RuntimeError("parser work root must be a 0700 directory of this user, not a symlink")
    try:
        return workfiles.open_directory(str(root))
    except workfiles.WorkFileError:
        raise RuntimeError("parser work root cannot be opened") from None


def _make_workdir(root_fd: int) -> str:
    """A new, uniquely named 0700 work directory inside the root (by descriptor)."""
    for _ in range(100):
        name = f"{_WORKDIR_PREFIX}{os.urandom(8).hex()}"
        try:
            os.mkdir(name, 0o700, dir_fd=root_fd)
        except FileExistsError:
            continue
        return name
    raise RuntimeError("no unique parser work directory")


def _kill(process: subprocess.Popen[bytes]) -> None:
    with contextlib.suppress(ProcessLookupError, PermissionError):
        os.killpg(process.pid, signal.SIGKILL)
    process.kill()
    process.wait()


def _result(returncode: int, workdir_fd: int, limits: ParserLimits) -> SandboxResult | _OcrPending:
    """The child's verdict. Its output file is read through the work directory's descriptor
    (:mod:`.workfiles`: no links, FIFOs, devices or hard links; within the output cap); a
    document is decoded once, validated and returned as the child wrote it (no
    re-serialisation)."""
    if returncode == EXIT_RESOURCE or -returncode in _RESOURCE_SIGNALS:
        return SandboxResult(None, codes.PARSE_RESOURCE_LIMIT)
    if returncode != 0:
        return SandboxResult(None, codes.PARSE_CRASHED)
    try:
        try:
            data = workfiles.read_file(workdir_fd, _OUTPUT, limits.output_cap)
        except workfiles.WorkFileError:
            return SandboxResult(None, codes.PARSE_OUTPUT_INVALID)
        result = loads(data)
        if not isinstance(result, dict) or set(result) not in (
            {"rejected"},
            {"document"},
            {"document", "ocr"},
        ):
            return SandboxResult(None, codes.PARSE_OUTPUT_INVALID)
        if "rejected" in result:
            reason = result["rejected"]
            if isinstance(reason, str) and reason in codes.PARSE_REASONS:
                return SandboxResult(None, reason)
            return SandboxResult(None, codes.PARSE_OUTPUT_INVALID)
        document = validate_document(result["document"], limits.max_units)
        if "ocr" in result:
            return _OcrPending(document, _exported(result["ocr"], len(document["units"]), limits))
    except (OSError, ValueError, RecursionError):
        return SandboxResult(None, codes.PARSE_OUTPUT_INVALID)
    # The document is the value of the only key: strip the canonical wrapper '{"document":' ... '}'.
    prefix = b'{"document":'
    if not (data.startswith(prefix) and data.endswith(b"}")):
        return SandboxResult(None, codes.PARSE_OUTPUT_INVALID)
    return SandboxResult(data[len(prefix) : -1], None)


def _exported(value: object, units: int, limits: ParserLimits) -> list[OcrImage]:
    """The child's list of exported images; raises ValueError unless well-formed and bounded."""
    if not isinstance(value, list) or not value or len(value) > limits.ocr_max_images:
        raise ValueError("ocr list")
    if units + len(value) > limits.max_units:
        raise ValueError("too many units")
    exported: list[OcrImage] = []
    for item in value:
        if not isinstance(item, dict) or set(item) not in ({"file", "unit"}, {"file", "unit", "coverage"}):
            raise ValueError("ocr item")
        file, unit, coverage = item["file"], item["unit"], item.get("coverage")
        if not isinstance(file, str) or not EXPORT_NAME.match(file):
            raise ValueError("ocr file")
        if not isinstance(unit, str) or not unit.startswith("ocr:") or len(unit) > 4096:
            raise ValueError("ocr unit")
        if coverage is not None and not (
            isinstance(coverage, str)
            and (coverage == COVERAGE_UNIT or coverage.endswith("/" + COVERAGE_UNIT))
            and not coverage.startswith("ocr:")
            and len(coverage) <= 4096
        ):
            raise ValueError("ocr coverage")
        exported.append(OcrImage(unit, file, coverage))
    if len({image.file for image in exported}) != len(exported):
        raise ValueError("ocr files")
    return exported


def _with_ocr(
    pending: _OcrPending, workdir_fd: int, limits: ParserLimits, ocr: Tesseract | None
) -> SandboxResult:
    """OCR of the exported images (parent only), appended as text units; re-serialised."""
    try:
        units, version, unread = recognise_all(pending.images, workdir_fd, limits, ocr)
    except OcrRejectedError as e:
        return SandboxResult(None, e.reason)
    listed = [dict(unit) for unit in pending.document["units"]]
    add_unread(listed, unread)
    document = {"format": pending.document["format"], "units": [*listed, *units]}
    try:
        output = dumps(validate_document(document, limits.max_units))
    except ValueError:
        return SandboxResult(None, codes.PARSE_OUTPUT_INVALID)
    if len(output) > limits.output_cap:
        return SandboxResult(None, codes.PARSE_RESOURCE_LIMIT)
    return SandboxResult(output, None, version)


def sweep_workdirs(root: Path | None = None, older_than: float = 1200.0, now: float | None = None) -> int:
    """Removes parser work directories left by a killed stage (start-up sweep). Only this
    module's own ``psc-parse-*`` directories older than ``older_than`` seconds are touched."""
    base = root or default_work_root()
    if not base.is_dir():
        return 0
    limit = (time.time() if now is None else now) - older_than
    removed = 0
    for entry in base.iterdir():
        if entry.name.startswith(_WORKDIR_PREFIX) and not entry.is_symlink() and entry.is_dir():
            if entry.lstat().st_mtime <= limit:
                shutil.rmtree(entry, ignore_errors=True)
                removed += 1
    return removed


ParseFunction = Callable[[bytes, str, ParserLimits], SandboxResult]

if __name__ == "__main__":
    # Run the imported module, not this __main__ copy: the document modules (pdf, ooxml) import
    # psc_evidence.pipeline.parser, and its ParseRejectedError must be the one main() catches.
    from psc_evidence.pipeline import parser as _canonical

    sys.exit(_canonical.main())
