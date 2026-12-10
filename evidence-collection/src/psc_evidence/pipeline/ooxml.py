"""DOCX, XLSX and PPTX with the standard library, inside the parser child only (ADR-0010).

The package is opened with the parser's zip checks (layout, overlapping entries, names, ratio,
size and entry budgets) and every XML part goes through the parser's hardened expat setup
(DOCTYPE, entity declarations and external entities refused). Parts are classified by their
**content type** (``[Content_Types].xml``) and relationship type, never by path:

* ``[Content_Types].xml`` must declare the main part of the declared kind; another OOXML kind is
  ``type_mismatch``. VBA projects, Excel 4 macro sheets and ActiveX controls (by part name or
  content type, including macro-enabled main parts) are ``macro_content``. Legacy binary Office
  files (OLE) are ``unsupported_type``, and so is any part that is an OLE object (OLE signature,
  ``oleObject`` content type or relationship type), wherever it is.
* XML parts: text by local name (a renamed namespace prefix hides nothing): all character data,
  so deleted (``w:delText``), hidden (``w:vanish``) and field-code (``w:instrText``) text are
  included, plus attribute-held text (field instructions, DDE, document variables, form-field
  and content-control list values, pivot-cache items, alt text). Fields and DDE are never
  evaluated. SVG images are XML too and are read the same way.
* XLSX: every worksheet (by content type), whatever its visibility, as a ``csv`` unit with shared
  strings resolved, and its formulas as a ``text`` unit; the workbook's sheet names, states and
  defined names.
* Relationships with ``TargetMode="External"`` are listed in an ``external-relationships`` unit;
  nothing is ever fetched.
* Embedded packages (OOXML, PDF, zip) are parsed through the kind dispatch (depth and entry
  limits apply). PNG, JPEG and TIFF images are exported for OCR.
* Every other part (EMF/WMF/GIF media, altChunk HTML/MHT/RTF, fonts, printer settings, parts
  without a content type...) is not read, and is listed by part name and content type in a
  ``coverage:unread`` unit: nothing is omitted silently.
"""

from __future__ import annotations

import posixpath
import re
import zipfile
from collections.abc import Callable
from typing import Any

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.parser import (
    IMAGE_KINDS,
    KIND_BY_TYPE,
    OLE_MAGIC,
    Context,
    clean_text,
    join,
    open_zip,
    parse_xml,
    read_entry,
    reject,
    truncate,
    units_of,
    xml_events,
)

_CT = "application/vnd.openxmlformats-officedocument"
MAIN_TYPES = {
    "docx": f"{_CT}.wordprocessingml.document.main+xml",
    "xlsx": f"{_CT}.spreadsheetml.sheet.main+xml",
    "pptx": f"{_CT}.presentationml.presentation.main+xml",
}
WORKSHEET_TYPE = f"{_CT}.spreadsheetml.worksheet+xml"
SHARED_STRINGS_TYPE = f"{_CT}.spreadsheetml.sharedstrings+xml"
OLE_OBJECT_TYPE = f"{_CT}.oleobject"
_PROPERTY_TYPES = frozenset(
    {
        "application/vnd.openxmlformats-package.core-properties+xml",
        f"{_CT}.extended-properties+xml",
        f"{_CT}.custom-properties+xml",
    }
)
SVG_TYPE = "image/svg+xml"
RELATIONSHIPS_TYPE = "application/vnd.openxmlformats-package.relationships+xml"
_RELATIONSHIPS_PART = re.compile(r"(?:^|/)_rels/[^/]+\.rels$")
_DATA_URI_TYPE = re.compile(r"^data:([A-Za-z0-9.+/-]{1,64})")
CONTENT_TYPES = "[Content_Types].xml"
COVERAGE_UNIT = "coverage:unread"
_CELL = re.compile(r"^([A-Z]{1,3})(\d{1,7})$")
_MACRO_TYPES = ("macroenabled", "vbaproject", "activex", "macrosheet", "vbadata")
_EMBEDDED_KINDS = frozenset({"pdf", "zip", "docx", "xlsx", "pptx"})
_OLE_RELATIONSHIPS = frozenset({"oleobject"})
_TEXT_TYPES = frozenset({"text/plain"})
# Elements that end a line, or a cell, in the text of a part (by local name).
_LINE_END = frozenset({"p", "tr", "row", "si", "comment", "sp", "txBody", "definedName", "sheet", "text"})
_LINE_BREAK = frozenset({"br", "cr"})
_CELL_END = frozenset({"tab", "tc", "c"})
# Attributes whose values are text a reader or Office shows or acts on: on any element...
_TEXT_ATTRIBUTES = frozenset({"instr", "ddeService", "ddeTopic"})
# ...and on specific elements (local names): pivot-cache items, document variables, form-field
# and content-control values, alt text and tooltips.
_ELEMENT_TEXT_ATTRIBUTES = frozenset(
    {
        ("s", "v"),
        ("n", "v"),
        ("d", "v"),
        ("e", "v"),
        ("cacheField", "name"),
        ("docVar", "val"),
        ("listEntry", "val"),
        ("default", "val"),
        ("statusText", "val"),
        ("helpText", "val"),
        ("listItem", "displayText"),
        ("listItem", "value"),
        ("alias", "val"),
        ("tag", "val"),
        ("docPr", "descr"),
        ("docPr", "title"),
        ("cNvPr", "descr"),
        ("cNvPr", "title"),
        ("hyperlink", "tooltip"),
    }
)


def _local(name: str) -> str:
    return name.rsplit("}", 1)[-1]


def _events(
    data: bytes,
    limits: ParserLimits,
    start: Callable[[str, dict[str, str]], None],
    end: Callable[[str], None],
    chars: Callable[[str], None],
) -> None:
    def local_start(name: str, attrs: dict[str, str]) -> None:
        start(_local(name), {_local(key): value for key, value in attrs.items()})

    xml_events(
        data,
        start=local_start,
        end=lambda name: end(_local(name)),
        chars=chars,
        max_depth=limits.ooxml_xml_max_depth,
        max_elements=limits.ooxml_xml_max_elements,
        namespaces=True,
    )


def _is_macro_part(part: str) -> bool:
    lower = part.lower()
    base = lower.rsplit("/", 1)[-1]
    return (
        base in ("vbaproject.bin", "vbadata.xml", "vbaprojectsignature.bin")
        or "/macrosheets/" in f"/{lower}"
        or "/activex/" in f"/{lower}"
    )


class _Types:
    """``[Content_Types].xml``: defaults by extension and overrides by part name."""

    def __init__(self, data: bytes, limits: ParserLimits) -> None:
        self.defaults: dict[str, str] = {}
        self.overrides: dict[str, str] = {}

        def start(element: str, attrs: dict[str, str]) -> None:
            value = attrs.get("ContentType", "").strip().lower()
            if element == "Default" and "Extension" in attrs:
                self.defaults[attrs["Extension"].strip().lower()] = value
            elif element == "Override" and "PartName" in attrs:
                self.overrides[attrs["PartName"].strip().lower()] = value

        _events(data, limits, start, lambda _e: None, lambda _c: None)

    def all(self) -> list[str]:
        return [*self.defaults.values(), *self.overrides.values()]

    def of(self, part: str) -> str:
        lower = part.lower()
        override = self.overrides.get(f"/{lower}")
        if override is not None:
            return override
        base = lower.rsplit("/", 1)[-1]
        # OPC: the extension is what follows the last dot of the name ("_rels/.rels" -> "rels").
        return self.defaults.get(base.rsplit(".", 1)[1], "") if "." in base else ""


def _check_types(types: _Types, kind: str) -> None:
    values = types.all()
    if any(marker in value for value in values for marker in _MACRO_TYPES):
        reject(codes.MACRO_CONTENT)
    if MAIN_TYPES[kind] in values:
        return
    if any(value.endswith(".main+xml") for value in values):
        reject(codes.TYPE_MISMATCH)  # another OOXML kind (or a template) declared as this one
    reject(codes.OOXML_MALFORMED)


def parse(data: bytes, kind: str, ctx: Context, depth: int, name: str) -> list[dict[str, Any]]:
    limits = ctx.limits
    if data.startswith(OLE_MAGIC):
        reject(codes.UNSUPPORTED_TYPE)  # legacy binary Office, or an encrypted OOXML package
    archive, infos = open_zip(data, limits, depth, ctx.budget)
    files = [info for info in infos if not info.is_dir()]
    if any(_is_macro_part(info.orig_filename) for info in files):
        reject(codes.MACRO_CONTENT)
    by_name = {info.orig_filename: info for info in files}
    if CONTENT_TYPES not in by_name:
        reject(codes.OOXML_MALFORMED)

    def read(info: zipfile.ZipInfo) -> bytes:
        return read_entry(archive, info, limits, ctx.budget)

    types = _Types(read(by_name[CONTENT_TYPES]), limits)
    _check_types(types, kind)

    # Relationships first: external targets are listed; internal targets give each part its
    # relationship type (an OLE object is refused by relationship type as well as content type).
    # Only _rels/*.rels parts with the relationships content type are relationship parts; any
    # other ".rels"-named part is classified like every other part.
    external: list[str] = []
    relationships: dict[str, str] = {}
    relationship_parts = {
        info.orig_filename
        for info in files
        if _RELATIONSHIPS_PART.search(info.orig_filename)
        and types.of(info.orig_filename) == RELATIONSHIPS_TYPE
    }
    for info in files:
        if info.orig_filename in relationship_parts:
            _relationships(read(info), info.orig_filename, limits, external, relationships)

    shared: list[str] = []
    if kind == "xlsx":
        for info in files:
            if types.of(info.orig_filename) == SHARED_STRINGS_TYPE:
                shared = _shared_strings(read(info), limits)
                break

    units: list[dict[str, Any]] = []
    unread: list[str] = []
    for info in files:
        part = info.orig_filename
        if part == CONTENT_TYPES or part in relationship_parts:
            continue
        content_type = types.of(part)
        if content_type == SHARED_STRINGS_TYPE and kind == "xlsx":
            continue  # resolved into the sheets
        content = read(info)
        relation = relationships.get(part.lower(), "")
        if content.startswith(OLE_MAGIC) or content_type == OLE_OBJECT_TYPE or relation in _OLE_RELATIONSHIPS:
            reject(codes.UNSUPPORTED_TYPE)  # OLE objects, wherever they are
        embedded = KIND_BY_TYPE.get(content_type)
        if embedded in _EMBEDDED_KINDS or embedded in IMAGE_KINDS:
            units.extend(units_of(embedded, content, ctx, depth + 1, join(name, part)))
        elif content_type == SVG_TYPE:
            hrefs: list[str] = []
            text = _text(content, limits, hrefs)
            if text:
                units.append({"name": join(name, part), "format": "text", "content": text})
            for href in hrefs:  # never fetched or decoded
                data_uri = _DATA_URI_TYPE.match(href)
                if href.lower().startswith("data:"):
                    media = data_uri.group(1).lower() if data_uri else "unknown"
                    unread.append(f"svg data URI not read: {part} ({media})")  # never the payload
                elif not href.startswith("#"):
                    external.append(f"{part}: svg href -> {truncate(clean_text(href), 4_096)}")
        elif _is_xml(content_type):
            units.extend(_xml_part(kind, part, content_type, content, shared, ctx, name))
        elif content_type in _TEXT_TYPES:
            text = clean_text(content.decode("utf-8", "replace"))
            if text.strip():
                units.append({"name": join(name, part), "format": "text", "content": text})
        else:
            unread.append(f"ooxml part not read: {part} ({content_type or 'no content type'})")
    if external:
        units.append(
            {"name": join(name, "external-relationships"), "format": "text", "content": "\n".join(external)}
        )
    if unread:
        units.append({"name": join(name, COVERAGE_UNIT), "format": "text", "content": "\n".join(unread)})
    return units


def _is_xml(content_type: str) -> bool:
    return content_type.endswith("+xml") or content_type in ("application/xml", "text/xml")


def _relationships(
    data: bytes, part: str, limits: ParserLimits, external: list[str], internal: dict[str, str]
) -> None:
    """External targets as lines; internal targets (resolved to part names) with their type."""
    folder = posixpath.dirname(posixpath.dirname(part))  # "word/_rels/x.rels" -> "word"

    def start(element: str, attrs: dict[str, str]) -> None:
        if element != "Relationship":
            return
        relation = attrs.get("Type", "").rsplit("/", 1)[-1]
        target = attrs.get("Target", "")
        if attrs.get("TargetMode", "").strip().lower() == "external":
            external.append(clean_text(f"{part}: {relation} -> {target}"))
            return
        resolved = target.lstrip("/") if target.startswith("/") else posixpath.join(folder, target)
        internal[posixpath.normpath(resolved).lower()] = relation.lower()

    _events(data, limits, start, lambda _e: None, lambda _c: None)


def _xml_part(
    kind: str, part: str, content_type: str, data: bytes, shared: list[str], ctx: Context, name: str
) -> list[dict[str, Any]]:
    limits = ctx.limits
    unit = join(name, part)
    if content_type in _PROPERTY_TYPES:
        return [{"name": unit, "format": "xml", "content": parse_xml(data, limits)}]
    if kind == "xlsx" and content_type == WORKSHEET_TYPE:
        rows, formulas = _sheet(data, shared, ctx)
        units: list[dict[str, Any]] = [{"name": unit, "format": "csv", "content": rows}]
        if formulas:
            units.append({"name": f"{unit}:formulas", "format": "text", "content": "\n".join(formulas)})
        return units
    if kind == "xlsx" and content_type == MAIN_TYPES["xlsx"]:
        text = _workbook(data, limits)
    else:
        text = _text(data, limits)
    return [{"name": unit, "format": "text", "content": text}] if text.strip() else []


def _text(data: bytes, limits: ParserLimits, hrefs: list[str] | None = None) -> str:
    """All character data of a part, with line and cell breaks by element, plus attribute-held
    text (fields, DDE, variables, list values, pivot items, alt text). With ``hrefs`` (SVG), every
    ``href``/``xlink:href`` value is collected there."""
    out: list[str] = []

    def start(element: str, attrs: dict[str, str]) -> None:
        if hrefs is not None and attrs.get("href"):
            hrefs.append(attrs["href"].strip())
        for key, value in attrs.items():
            if key in _TEXT_ATTRIBUTES or (element, key) in _ELEMENT_TEXT_ATTRIBUTES:
                out.append(f" [{key}: {value}] ")
        if element in _LINE_BREAK:
            out.append("\n")

    def end(element: str) -> None:
        if element in _LINE_END:
            out.append("\n")
        elif element in _CELL_END:
            out.append("\t")

    _events(data, limits, start, end, out.append)
    lines = (line.strip() for line in clean_text("".join(out)).splitlines())
    return "\n".join(line for line in lines if line)


def _shared_strings(data: bytes, limits: ParserLimits) -> list[str]:
    strings: list[str] = []
    current: list[str] = []
    inside = 0

    def start(element: str, _attrs: dict[str, str]) -> None:
        nonlocal inside
        if element == "si":
            current.clear()
        elif element == "t":
            inside += 1

    def end(element: str) -> None:
        nonlocal inside
        if element == "si":
            strings.append(clean_text("".join(current)))
        elif element == "t":
            inside -= 1

    def chars(value: str) -> None:
        if inside:
            current.append(value)

    _events(data, limits, start, end, chars)
    return strings


def _column(ref: str | None, default: int) -> int:
    if not ref:
        return default
    match = _CELL.match(ref)
    if match is None:
        reject(codes.OOXML_MALFORMED)
    index = 0
    for letter in match.group(1):
        index = index * 26 + ord(letter) - 64
    return index - 1


def _sheet(data: bytes, shared: list[str], ctx: Context) -> tuple[list[list[str]], list[str]]:
    """Rows (cells placed by column, shared strings resolved) and ``ref<TAB>=formula`` lines.

    Shared strings were cleaned once when read and are placed by reference (no copy per cell);
    their resolved UTF-8 bytes count against ``ooxml_max_resolved_bytes`` (archive_too_large)."""
    limits = ctx.limits
    sizes = [len(value.encode("utf-8")) for value in shared]
    rows: list[list[str]] = []
    formulas: list[str] = []
    row: list[str] | None = None
    cell: dict[str, str | None] = {}
    buffers: dict[str, list[str]] = {}
    capture: str | None = None
    inline = False

    def start(element: str, attrs: dict[str, str]) -> None:
        nonlocal row, capture, inline
        if element == "row":
            row = []
        elif element == "c":
            cell.clear()
            cell.update(ref=attrs.get("r"), type=attrs.get("t"))
            buffers.clear()
        elif element == "is":
            inline = True
        elif element in ("v", "f") or (element == "t" and inline):
            capture = "is" if element == "t" else element
            buffers.setdefault(capture, [])

    def end(element: str) -> None:
        nonlocal row, capture, inline
        if element in ("v", "f", "t"):
            capture = None
        elif element == "is":
            inline = False
        elif element == "c":
            if row is None:
                reject(codes.OOXML_MALFORMED)
            value = "".join(buffers.get("v", []))
            if cell.get("type") == "s":
                if not value.isdigit() or int(value) >= len(shared):
                    reject(codes.OOXML_MALFORMED)
                index = int(value)
                ctx.budget.resolved += sizes[index]
                if ctx.budget.resolved > limits.ooxml_max_resolved_bytes:
                    reject(codes.ARCHIVE_TOO_LARGE)
                value = shared[index]  # already clean
            else:
                if cell.get("type") == "inlineStr":
                    value = "".join(buffers.get("is", []))
                value = clean_text(value)
            column = _column(cell.get("ref"), len(row))
            if column >= limits.csv_max_columns:
                reject(codes.OOXML_MALFORMED)
            if column >= len(row):
                row.extend([""] * (column + 1 - len(row)))
            row[column] = value
            formula = "".join(buffers.get("f", []))
            if formula:
                formulas.append(clean_text(f"{cell.get('ref') or column}\t={formula}"))
        elif element == "row" and row is not None:
            rows.append(row)
            row = None

    def chars(value: str) -> None:
        if capture is not None:
            buffers[capture].append(value)

    _events(data, limits, start, end, chars)
    return rows, formulas


def _workbook(data: bytes, limits: ParserLimits) -> str:
    """Sheet names with their visibility, and defined names with their formulas."""
    lines: list[str] = []
    defined: list[str] = []
    current: str | None = None

    def start(element: str, attrs: dict[str, str]) -> None:
        nonlocal current
        if element == "sheet":
            lines.append(f"sheet: {attrs.get('name', '')} ({attrs.get('state', 'visible')})")
        elif element == "definedName":
            current = attrs.get("name", "")
            defined.clear()

    def end(element: str) -> None:
        nonlocal current
        if element == "definedName" and current is not None:
            lines.append(f"defined name: {current} = {''.join(defined)}")
            current = None

    def chars(value: str) -> None:
        if current is not None:
            defined.append(value)

    _events(data, limits, start, end, chars)
    return clean_text("\n".join(lines))
