"""PDF extraction with pypdf, inside the parser child only (ADR-0010 stage 3; gate #28).

What is extracted, as ``text`` units (names relative to the PDF's own unit name):

* ``page-N``: the page's text layer;
* ``page-N:annotations``: annotation subtypes, contents, titles and their actions;
* ``form-fields``, ``outline``, ``metadata``: field names and values, outline titles, document
  information;
* ``actions``: JavaScript, OpenAction, Launch, URI, SubmitForm, GoToR and every other action,
  with its type and target. **Nothing is executed, followed or fetched**: actions are only
  reported, so DLP sees them;
* ``xfa`` and ``xmp`` (``xml`` units) through the hardened XML path;
* embedded files, recursed through the parser's kind dispatch within the archive depth and entry
  limits (an executable or other unsupported type refuses the document);
* pages without a text layer: their image XObjects are exported for OCR, which the parent runs
  after this process exits (``ocr:page-N``).

Bounds: pypdf's own limits (``pypdf.Configuration``) are tightened, the ``jbig2dec`` subprocess
is disabled, and every stream pypdf decodes is counted: one stream above
``pdf_max_stream_bytes`` is a decompression bomb (``compression_ratio``), the running total above
``pdf_max_decoded_bytes`` is ``archive_too_large``. Pages, objects and the depth of every tree we
walk are limited; encrypted PDFs are refused (no password is ever tried). Any other failure inside
pypdf is ``pdf_malformed``.
"""

from __future__ import annotations

import io
import logging
import os
from collections.abc import Iterator
from dataclasses import dataclass, field
from typing import Any

import pypdf
from pypdf import filters as pdf_filters
from pypdf.errors import LimitReachedError
from pypdf.generic import (
    ArrayObject,
    DictionaryObject,
    IndirectObject,
    StreamObject,
)

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.parser import (
    KIND_BY_EXTENSION,
    Context,
    ParseRejectedError,
    clean_text,
    join,
    parse_xml,
    reject,
    safe_name,
    truncate,
    units_of,
)

PDF_MAGIC = b"%PDF-"
_EOCD = b"PK\x05\x06"
_EOCD_SEARCH = 22 + 0xFFFF  # a zip reader looks for its directory this far from the end
_TRAILING_ALLOWED = b" \t\r\n\x00\x0c"
_MAX_DESCRIBE = 4_096  # characters of one action target or value
_MAX_ARRAY_DESCRIBE = 16
_FORM_DEPTH = 3  # Form XObject levels searched for images
COVERAGE_UNIT = "coverage:unread"

logging.getLogger("pypdf").setLevel(logging.CRITICAL)  # no content in logs


@dataclass
class _State:
    ctx: Context
    depth: int
    name: str
    reason: str | None = None  # a budget hit pypdf may have swallowed
    seen_files: set[int] = field(default_factory=set)
    unread: list[str] = field(default_factory=list)  # the coverage:unread unit (never silent)

    @property
    def limits(self) -> ParserLimits:
        return self.ctx.limits

    def fail(self, reason: str) -> None:
        self.reason = self.reason or reason
        reject(self.reason)


_ACTIVE: list[_State] = []
_ORIGINAL_DECODE = pdf_filters.decode_stream_data


def _counted_decode(stream: StreamObject) -> bytes:
    """pypdf's stream decoder, counted against the parse's running budget."""
    state = _ACTIVE[-1] if _ACTIVE else None
    if state is not None and state.reason is not None:
        reject(state.reason)  # a budget already ran out (pypdf may have swallowed it): stop decoding
    try:
        data: bytes = _ORIGINAL_DECODE(stream)
    except LimitReachedError:
        if state is not None:
            state.fail(codes.COMPRESSION_RATIO)
        raise
    if state is not None:
        if len(data) > state.limits.pdf_max_stream_bytes:
            state.fail(codes.COMPRESSION_RATIO)
        state.ctx.budget.decoded += len(data)
        if state.ctx.budget.decoded > state.limits.pdf_max_decoded_bytes:
            state.fail(codes.ARCHIVE_TOO_LARGE)
    return data


# EncodedStreamObject.get_data imports decode_stream_data from the module at each call, so every
# stream pypdf decodes (content, object and xref streams, attachments) passes through here.
pdf_filters.decode_stream_data = _counted_decode


def _configuration(limits: ParserLimits) -> pypdf.Configuration:
    cap = limits.pdf_max_stream_bytes
    return pypdf.Configuration().with_overwrites(
        jbig2dec_binary=None,  # pypdf would start a subprocess (refused by the audit hook anyway)
        disable_legacy_handling=True,
        maximum_declared_stream_length=limits.max_input_bytes,
        array_based_stream_maximum_output_length=cap,
        jbig2_maximum_output_length=cap,
        lzw_maximum_output_length=cap,
        run_length_maximum_output_length=cap,
        zlib_maximum_output_length=cap,
        brotli_maximum_output_length=cap,
        image_maximum_buffer_size=cap,
        stream_decoding_work_maximum_length=2 * cap,
        page_tree_maximum_entries=4 * limits.pdf_max_pages + 64,
        page_tree_maximum_depth=limits.pdf_max_depth,
        outline_maximum_depth=limits.pdf_max_depth,
        form_fields_maximum_depth=limits.pdf_max_depth,
        named_destinations_maximum_depth=limits.pdf_max_depth,
        embedded_files_maximum_count=limits.archive_max_entries,
        embedded_files_maximum_output_length=limits.pdf_max_decoded_bytes,
    )


def check_structure(data: bytes) -> None:
    """The PDF starts with its header and nothing a zip reader would find follows or ends it."""
    if not data.startswith(PDF_MAGIC):
        reject(codes.POLYGLOT if PDF_MAGIC in data[:1024] else codes.TYPE_MISMATCH)
    end = data.rfind(b"%%EOF")
    if end < 0:
        reject(codes.PDF_MALFORMED)
    if data[end + 5 :].strip(_TRAILING_ALLOWED):
        reject(codes.POLYGLOT)  # data appended after the last %%EOF
    if _EOCD in data[-_EOCD_SEARCH:]:
        reject(codes.POLYGLOT)  # a zip central directory inside the PDF


def parse(data: bytes, ctx: Context, depth: int, name: str) -> list[dict[str, Any]]:
    if depth > ctx.limits.archive_max_depth:
        reject(codes.ARCHIVE_TOO_DEEP)
    check_structure(data)
    state = _State(ctx, depth, name)
    _ACTIVE.append(state)
    try:
        with pypdf.apply_configuration(_configuration(ctx.limits)):
            units = _extract(data, state)
    except ParseRejectedError as e:
        reject(state.reason or e.reason)
    except MemoryError:
        raise
    except RecursionError:  # deep nesting inside pypdf's object parser
        reject(state.reason or codes.PDF_MALFORMED)
    except Exception:  # noqa: BLE001 - anything pypdf raises on hostile input is a rejection
        reject(state.reason or codes.PDF_MALFORMED)
    finally:
        _ACTIVE.pop()
    if state.reason is not None:
        reject(state.reason)
    return units


def _resolve(value: Any) -> Any:
    return value.get_object() if isinstance(value, IndirectObject) else value


def _text_of(value: Any) -> str:
    if isinstance(value, bytes):
        return value.decode("latin-1")
    return str(value)


def _describe(value: Any, state: _State, depth: int = 0) -> str:
    """A bounded, printable description of an action target or field value."""
    value = _resolve(value)
    if depth > 4 or value is None:
        return ""
    if isinstance(value, StreamObject):
        text = value.get_data().decode("latin-1")
    elif isinstance(value, DictionaryObject):
        parts = [
            _describe(value[key], state, depth + 1)
            for key in ("/UF", "/F", "/DOS", "/Unix", "/Mac", "/URI", "/P", "/N")
            if key in value
        ]
        text = " ".join(part for part in parts if part)
    elif isinstance(value, ArrayObject):
        text = " ".join(_describe(item, state, depth + 1) for item in list(value)[:_MAX_ARRAY_DESCRIBE])
    else:
        text = _text_of(value)
    return truncate(clean_text(text), _MAX_DESCRIBE)


def _actions(action: Any, where: str, out: list[str], state: _State) -> None:
    """Every action of a chain (``/Next``), described; never executed or followed."""
    stack: list[tuple[Any, int]] = [(action, 0)]
    count = 0
    while stack:
        current, depth = stack.pop()
        current = _resolve(current)
        if isinstance(current, ArrayObject):
            if depth == 0:  # an explicit destination (OpenAction [page /Fit])
                out.append(f"{where}: destination {_describe(current, state)}")
                continue
            stack.extend((item, depth) for item in current)
            continue
        if not isinstance(current, DictionaryObject):
            continue
        count += 1
        if depth > state.limits.pdf_max_depth or count > state.limits.pdf_max_objects:
            state.fail(codes.PDF_MALFORMED)
        kind = _text_of(current.get("/S", "unknown")).lstrip("/")
        targets = [
            f"{key.lstrip('/')}={_describe(current[key], state)}"
            for key in ("/JS", "/URI", "/F", "/Win", "/D", "/N", "/T", "/Fields")
            if key in current
        ]
        out.append(f"{where}: {kind} {' '.join(targets)}".rstrip())
        if "/Next" in current:
            stack.append((current["/Next"], depth + 1))


def _additional_actions(holder: DictionaryObject, where: str, out: list[str], state: _State) -> None:
    triggers = _resolve(holder.get("/AA"))
    if isinstance(triggers, DictionaryObject):
        for event, action in triggers.items():
            _actions(action, f"{where} {event.lstrip('/')}", out, state)


def _name_tree(root: Any, state: _State) -> Iterator[tuple[str, Any]]:
    """Leaves of a name tree, iteratively, with depth, count and cycle limits."""
    stack: list[tuple[Any, int]] = [(root, 0)]
    seen: set[int] = set()
    count = 0
    while stack:
        node, depth = stack.pop()
        node = _resolve(node)
        if not isinstance(node, DictionaryObject) or id(node) in seen:
            continue
        seen.add(id(node))
        if depth > state.limits.pdf_max_depth:
            state.fail(codes.PDF_MALFORMED)
        names = _resolve(node.get("/Names"))
        if isinstance(names, ArrayObject):
            items = list(names)
            for index in range(0, len(items) - 1, 2):
                count += 1
                if count > state.limits.pdf_max_objects:
                    state.fail(codes.PDF_MALFORMED)
                yield _text_of(_resolve(items[index])), items[index + 1]
        kids = _resolve(node.get("/Kids"))
        if isinstance(kids, ArrayObject):
            stack.extend((kid, depth + 1) for kid in reversed(list(kids)))


def _extract(data: bytes, state: _State) -> list[dict[str, Any]]:
    limits = state.limits
    reader = pypdf.PdfReader(io.BytesIO(data), strict=False)
    if reader.is_encrypted:
        reject(codes.PDF_ENCRYPTED)
    objects = sum(len(section) for section in reader.xref.values()) + len(reader.xref_objStm)
    if objects > limits.pdf_max_objects:
        reject(codes.PDF_MALFORMED)
    pages = len(reader.pages)
    if pages > limits.pdf_max_pages:
        reject(codes.PDF_TOO_MANY_PAGES)
    catalog = _resolve(reader.trailer["/Root"])
    if not isinstance(catalog, DictionaryObject):
        reject(codes.PDF_MALFORMED)

    units: list[dict[str, Any]] = []
    actions: list[str] = []

    def text_unit(unit: str, lines: list[str] | str) -> None:
        content = lines if isinstance(lines, str) else "\n".join(lines)
        if content.strip():
            units.append({"name": join(state.name, unit), "format": "text", "content": content})

    for number, page in enumerate(reader.pages, 1):
        text = clean_text(page.extract_text() or "")
        found, too_deep = _page_images(page, state)
        if text.strip():
            text_unit(f"page-{number}", text)
            if found:  # OCR runs only for pages without a text layer
                state.unread.append(f"pdf image on a page with text, not read: page-{number} ({len(found)})")
        else:
            _export_images(found, number, state)
        if too_deep:
            state.unread.append(f"pdf form XObjects nested too deep, not read: page-{number} ({too_deep})")
        inline = _inline_images(page)
        if inline:
            state.unread.append(f"pdf inline image, not read: page-{number} ({inline})")
        annotations: list[str] = []
        for annotation in _list(page.get("/Annots")):
            _annotation(annotation, number, annotations, actions, state, units)
        text_unit(f"page-{number}:annotations", annotations)
        _additional_actions(page, f"page-{number}", actions, state)
        if state.reason is not None:
            reject(state.reason)

    if "/OpenAction" in catalog:
        _actions(catalog["/OpenAction"], "OpenAction", actions, state)
    _additional_actions(catalog, "document", actions, state)
    names = _resolve(catalog.get("/Names"))
    if isinstance(names, DictionaryObject):
        for key, action in _name_tree(names.get("/JavaScript"), state):
            _actions(action, f"JavaScript {clean_text(key)}", actions, state)
        for key, spec in _name_tree(names.get("/EmbeddedFiles"), state):
            units.extend(_embedded(spec, key, state))

    acroform = _resolve(catalog.get("/AcroForm"))
    if isinstance(acroform, DictionaryObject):
        text_unit("form-fields", _fields(acroform, actions, state))
        xfa = _xfa(acroform.get("/XFA"))
        if xfa:
            units.append(
                {"name": join(state.name, "xfa"), "format": "xml", "content": parse_xml(xfa, limits)}
            )
    text_unit("outline", _outline(catalog.get("/Outlines"), actions, state))
    text_unit("metadata", _info(reader.trailer.get("/Info")))
    metadata = _resolve(catalog.get("/Metadata"))
    if isinstance(metadata, StreamObject):
        xmp = metadata.get_data()
        if xmp.strip():
            units.append(
                {"name": join(state.name, "xmp"), "format": "xml", "content": parse_xml(xmp, limits)}
            )
    text_unit("actions", actions)
    text_unit(COVERAGE_UNIT, state.unread)
    return units


def _list(value: Any) -> list[Any]:
    value = _resolve(value)
    return list(value) if isinstance(value, ArrayObject) else []


def _annotation(
    value: Any,
    page: int,
    lines: list[str],
    actions: list[str],
    state: _State,
    units: list[dict[str, Any]],
) -> None:
    annotation = _resolve(value)
    if not isinstance(annotation, DictionaryObject):
        return
    subtype = _text_of(annotation.get("/Subtype", "")).lstrip("/")
    parts = [subtype]
    for key in ("/T", "/Subj", "/Contents", "/RC", "/TU", "/V"):
        if key in annotation:
            parts.append(f"{key.lstrip('/')}: {_describe(annotation[key], state)}")
    lines.append(" | ".join(parts))
    if "/A" in annotation:
        _actions(annotation["/A"], f"page-{page} annotation {subtype}", actions, state)
    _additional_actions(annotation, f"page-{page} annotation {subtype}", actions, state)
    if _appearance_images(annotation):
        state.unread.append(f"pdf annotation appearance image, not read: page-{page} {subtype}")
    if "/AP" in annotation and "/Contents" not in annotation:
        # What it shows is drawn only in its appearance stream, which is not parsed: listed.
        state.unread.append(f"pdf annotation appearance without /Contents, not read: page-{page} {subtype}")
    if "/FS" in annotation:  # a file attachment annotation
        spec = _resolve(annotation["/FS"])
        units.extend(_embedded(spec, _describe(spec, state) or f"page-{page}-attachment", state))


def _fields(acroform: DictionaryObject, actions: list[str], state: _State) -> list[str]:
    lines: list[str] = []
    stack: list[tuple[Any, str, int]] = [(field, "", 0) for field in reversed(_list(acroform.get("/Fields")))]
    seen: set[int] = set()
    while stack:
        value, parent, depth = stack.pop()
        node = _resolve(value)
        if not isinstance(node, DictionaryObject) or id(node) in seen:
            continue
        seen.add(id(node))
        if depth > state.limits.pdf_max_depth or len(seen) > state.limits.pdf_max_objects:
            state.fail(codes.PDF_MALFORMED)
        partial = _describe(node["/T"], state) if "/T" in node else ""
        full = f"{parent}.{partial}" if parent and partial else parent or partial
        values = [
            f"{key.lstrip('/')}={_describe(node[key], state)}"
            for key in ("/V", "/DV", "/TU", "/Opt")
            if key in node
        ]
        if values:
            lines.append(f"{full}: {' '.join(values)}")
        if "/A" in node:
            _actions(node["/A"], f"field {full}", actions, state)
        _additional_actions(node, f"field {full}", actions, state)
        stack.extend((kid, full, depth + 1) for kid in reversed(_list(node.get("/Kids"))))
    return lines


def _outline(root: Any, actions: list[str], state: _State) -> list[str]:
    lines: list[str] = []
    node = _resolve(root)
    if not isinstance(node, DictionaryObject):
        return lines
    stack: list[tuple[Any, int]] = [(node.get("/First"), 1)]
    seen: set[int] = set()
    while stack:
        value, depth = stack.pop()
        item = _resolve(value)
        while isinstance(item, DictionaryObject) and id(item) not in seen:
            seen.add(id(item))
            if depth > state.limits.pdf_max_depth or len(seen) > state.limits.pdf_max_objects:
                state.fail(codes.PDF_MALFORMED)
            title = _describe(item["/Title"], state) if "/Title" in item else ""
            lines.append(f"{'  ' * (depth - 1)}{title}")
            if "/A" in item:
                _actions(item["/A"], f"outline {title}", actions, state)
            if "/First" in item:
                stack.append((item["/First"], depth + 1))
            item = _resolve(item.get("/Next"))
    return lines


def _info(value: Any) -> list[str]:
    info = _resolve(value)
    if not isinstance(info, DictionaryObject):
        return []
    lines = []
    for key, item in info.items():
        item = _resolve(item)
        if isinstance(item, (str, bytes)):
            lines.append(f"{key.lstrip('/')}: {truncate(clean_text(_text_of(item)), _MAX_DESCRIBE)}")
    return lines


def _xfa(value: Any) -> bytes:
    value = _resolve(value)
    if isinstance(value, StreamObject):
        return value.get_data()
    if isinstance(value, ArrayObject):
        parts = [_resolve(item) for item in list(value)[1::2]]
        return b"".join(part.get_data() for part in parts if isinstance(part, StreamObject))
    return b""


def _embedded(spec_value: Any, key: str, state: _State) -> list[dict[str, Any]]:
    """An embedded file, parsed by its extension like an archive entry; an external file
    reference (no embedded stream) is only reported."""
    spec = _resolve(spec_value)
    if not isinstance(spec, DictionaryObject) or id(spec) in state.seen_files:
        return []
    state.seen_files.add(id(spec))
    raw_name = _text_of(_resolve(spec.get("/UF", spec.get("/F", key))))
    streams = _resolve(spec.get("/EF"))
    stream = None
    if isinstance(streams, DictionaryObject):
        stream = _resolve(streams.get("/F", streams.get("/UF")))
    if not isinstance(stream, StreamObject):
        return [
            {
                "name": join(state.name, "external-file"),
                "format": "text",
                "content": truncate(clean_text(raw_name), _MAX_DESCRIBE),
            }
        ]
    if not safe_name(raw_name) or "/" in raw_name:
        reject(codes.UNSAFE_PATH)
    kind = KIND_BY_EXTENSION.get(os.path.splitext(raw_name)[1].lower())
    if kind is None:
        reject(codes.UNSUPPORTED_TYPE)
    budget = state.ctx.budget
    budget.entries += 1
    if budget.entries > state.limits.archive_max_entries:
        reject(codes.TOO_MANY_ENTRIES)
    content = stream.get_data()
    if state.reason is not None:
        reject(state.reason)
    return units_of(kind, content, state.ctx, state.depth + 1, join(state.name, raw_name))


# ---------- Images of pages without a text layer (exported for OCR in the parent) ----------


def _page_images(page: Any, state: _State) -> tuple[list[StreamObject], int]:
    """Image XObjects of a page (through up to three levels of Form XObjects), and the number of
    Form XObjects nested deeper (not read; listed in coverage)."""
    return _xobject_images(page.get("/Resources"), _FORM_DEPTH)


def _xobject_images(resources: Any, max_depth: int) -> tuple[list[StreamObject], int]:
    found: list[StreamObject] = []
    too_deep = 0
    stack: list[tuple[Any, int]] = [(resources, 0)]
    seen: set[int] = set()
    while stack:
        value, depth = stack.pop()
        holder = _resolve(value)
        if not isinstance(holder, DictionaryObject):
            continue
        xobjects = _resolve(holder.get("/XObject"))
        if not isinstance(xobjects, DictionaryObject):
            continue
        for item in xobjects.values():
            xobject = _resolve(item)
            if not isinstance(xobject, StreamObject) or id(xobject) in seen:
                continue
            seen.add(id(xobject))
            subtype = xobject.get("/Subtype")
            if subtype == "/Image":
                found.append(xobject)
            elif subtype == "/Form":  # images inside form XObjects
                if depth < max_depth:
                    stack.append((xobject.get("/Resources"), depth + 1))
                else:
                    too_deep += 1
    return found, too_deep


def _inline_images(page: Any) -> int:
    """Inline images (BI ... ID ... EI) in the page's content: never OCR'd, so counted."""
    contents = page.get_contents()
    if contents is None or b"BI" not in contents.get_data():
        return 0
    return sum(1 for _operands, operator in contents.operations if operator == b"INLINE IMAGE")


def _appearance_images(annotation: DictionaryObject) -> bool:
    """Whether the annotation's appearance streams draw images (not read; listed)."""
    appearance = _resolve(annotation.get("/AP"))
    if not isinstance(appearance, DictionaryObject):
        return False
    streams: list[Any] = []
    for value in appearance.values():
        value = _resolve(value)
        if isinstance(value, StreamObject):
            streams.append(value)
        elif isinstance(value, DictionaryObject):
            streams.extend(_resolve(item) for item in value.values())
    return any(
        isinstance(stream, StreamObject) and (_xobject_images(stream.get("/Resources"), _FORM_DEPTH)[0])
        for stream in streams
    )


def _export_images(found: list[StreamObject], number: int, state: _State) -> None:
    unit = f"ocr:{join(state.name, f'page-{number}')}"
    for index, image in enumerate(found, 1):
        state.ctx.add_image(unit if index == 1 else f"{unit}#{index}", _image_file(image, state))


def _filters(image: StreamObject) -> list[str]:
    value = _resolve(image.get("/Filter"))
    if value is None:
        return []
    if isinstance(value, ArrayObject):
        return [_text_of(_resolve(item)) for item in value]
    return [_text_of(value)]


def _components(image: StreamObject) -> int | None:
    space = _resolve(image.get("/ColorSpace"))
    if space in ("/DeviceGray", "/CalGray"):
        return 1
    if space in ("/DeviceRGB", "/CalRGB"):
        return 3
    if isinstance(space, ArrayObject) and space and space[0] == "/ICCBased":
        profile = _resolve(space[1]) if len(space) > 1 else None
        components = profile.get("/N") if isinstance(profile, StreamObject) else None
        return components if components in (1, 3) else None
    return None


def _image_file(image: StreamObject, state: _State) -> bytes:
    """The image as a file Tesseract reads: a JPEG stream as is, raw 1- or 8-bit grey or RGB
    samples as PNM. Other encodings (JBIG2, JPX, CCITT, indexed, CMYK) cannot be OCR'd here and
    refuse the document (ocr_failed), rather than pass a page unread."""
    width, height = image.get("/Width"), image.get("/Height")
    if not isinstance(width, int) or not isinstance(height, int) or width <= 0 or height <= 0:
        reject(codes.PDF_MALFORMED)
    if width * height > state.limits.image_max_pixels:
        reject(codes.IMAGE_TOO_LARGE)
    filters = _filters(image)
    if filters == ["/DCTDecode"]:
        return bytes(image._data)  # the JPEG itself: not decoded here
    if filters not in ([], ["/FlateDecode"]):
        reject(codes.OCR_FAILED)
    mask = image.get("/ImageMask") is True
    bits = 1 if mask else image.get("/BitsPerComponent")
    components = 1 if mask else _components(image)
    if components is None or bits not in (1, 8) or (bits == 1 and components != 1):
        reject(codes.OCR_FAILED)
    samples = image.get_data()
    if bits == 1:
        row = (width + 7) // 8
        expected = row * height
        if len(samples) < expected:
            reject(codes.OCR_FAILED)
        decode = _list(image.get("/Decode"))
        # PDF: sample 0 is black (or paints, for a mask) unless /Decode is [1 0]; PBM: 1 is black.
        pixels = samples[:expected]
        if decode[:2] != [1, 0]:
            pixels = bytes(byte ^ 0xFF for byte in pixels)
        return b"P4\n%d %d\n" % (width, height) + pixels
    expected = width * height * components
    if len(samples) < expected:
        reject(codes.OCR_FAILED)
    header = b"P5" if components == 1 else b"P6"
    return header + b"\n%d %d\n255\n" % (width, height) + samples[:expected]
