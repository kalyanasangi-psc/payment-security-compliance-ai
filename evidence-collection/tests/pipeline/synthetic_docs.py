"""Synthetic PDF, OOXML and image builders for the parser tests and gate #28.

Everything is built by hand at test time from the standard library: no binary fixture is
committed or downloaded. The only card number used is the well-known synthetic test PAN
4111 1111 1111 1111 (Luhn-valid, never issued).
"""

from __future__ import annotations

import hashlib
import io
import struct
import zipfile
import zlib

TEST_PAN = "4111111111111111"
TEST_PAN_SPACED = "4111 1111 1111 1111"

# ---------- PDF ----------


def stream(data: bytes, extra: bytes = b"") -> bytes:
    return b"<< /Length %d %s>>\nstream\n" % (len(data), extra) + data + b"\nendstream"


def pdf(
    objects: list[bytes], *, trailer: bytes = b"", header: bytes = b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n"
) -> bytes:
    """A PDF with a classic xref table; object 1 is the catalog."""
    out = io.BytesIO()
    out.write(header)
    offsets = []
    for number, body in enumerate(objects, 1):
        offsets.append(out.tell())
        out.write(b"%d 0 obj\n" % number + body + b"\nendobj\n")
    xref = out.tell()
    out.write(b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1))
    for offset in offsets:
        out.write(b"%010d 00000 n \n" % offset)
    out.write(
        b"trailer\n<< /Size %d /Root 1 0 R %s>>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, trailer, xref)
    )
    return out.getvalue()


def _escape(text: str) -> bytes:
    return text.encode("latin-1").replace(b"\\", b"\\\\").replace(b"(", b"\\(").replace(b")", b"\\)")


def text_pdf(
    text: str = "control evidence: firewall rule review completed",
    *,
    catalog_extra: bytes = b"",
    page_extra: bytes = b"",
    extra_objects: list[bytes] | None = None,
    trailer: bytes = b"",
) -> bytes:
    """One page with ``text``. Objects: 1 catalog, 2 pages, 3 page, 4 content, 5 font; extra
    objects follow from 6."""
    content = b"BT /F1 12 Tf 72 720 Td (" + _escape(text) + b") Tj ET"
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R " + catalog_extra + b">>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R "
        b"/Resources << /Font << /F1 5 0 R >> >> " + page_extra + b">>",
        stream(content),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        *(extra_objects or []),
    ]
    return pdf(objects, trailer=trailer)


def javascript_pdf() -> bytes:
    return text_pdf(
        catalog_extra=b"/OpenAction << /S /JavaScript /JS (app.alert\\('synthetic'\\)) >> "
        b"/Names << /JavaScript << /Names [(init) 6 0 R] >> >> ",
        extra_objects=[b"<< /S /JavaScript /JS (this.exportDataObject\\({cName: 'x'}\\)) >>"],
    )


def uri_pdf() -> bytes:
    return text_pdf(catalog_extra=b"/OpenAction << /S /URI /URI (https://example.invalid/beacon) >> ")


def launch_pdf() -> bytes:
    return text_pdf(
        page_extra=b"/Annots [6 0 R]",
        extra_objects=[
            b"<< /Type /Annot /Subtype /Link /Rect [0 0 10 10] "
            b"/A << /S /Launch /Win << /F (cmd.exe) /P (/c calc) >> >> >>"
        ],
    )


def embedded_file_pdf(file_name: str, data: bytes) -> bytes:
    return text_pdf(
        catalog_extra=b"/Names << /EmbeddedFiles << /Names [(" + _escape(file_name) + b") 6 0 R] >> >> ",
        extra_objects=[
            b"<< /Type /Filespec /F (" + _escape(file_name) + b") /EF << /F 7 0 R >> >>",
            stream(data, b"/Type /EmbeddedFile "),
        ],
    )


def encrypted_pdf() -> bytes:
    """A standard-security-handler /Encrypt dictionary (synthetic values; never decrypted)."""
    encrypt = (
        b"<< /Filter /Standard /V 2 /R 3 /Length 128 /P -3904 "
        b"/O <" + b"00" * 32 + b"> /U <" + b"00" * 32 + b"> >>"
    )
    return text_pdf(
        extra_objects=[encrypt],
        trailer=b"/Encrypt 6 0 R /ID [<%s> <%s>] " % (_FILE_ID.hex().encode(), _FILE_ID.hex().encode()),
    )


_PASSWORD_PAD = bytes.fromhex("28bf4e5e4e758a4164004e56fffa01082e2e00b6d0683e802f0ca9fe6453697a")
_FILE_ID = bytes.fromhex("00112233445566778899aabbccddeeff")


def _rc4(key: bytes, data: bytes) -> bytes:
    state = list(range(256))
    j = 0
    for i in range(256):
        j = (j + state[i] + key[i % len(key)]) % 256
        state[i], state[j] = state[j], state[i]
    out = bytearray()
    i = j = 0
    for byte in data:
        i = (i + 1) % 256
        j = (j + state[i]) % 256
        state[i], state[j] = state[j], state[i]
        out.append(byte ^ state[(state[i] + state[j]) % 256])
    return bytes(out)


def _rc4_rounds(key: bytes, data: bytes) -> bytes:
    for round_ in range(20):
        data = _rc4(bytes(b ^ round_ for b in key), data)
    return data


def owner_password_pdf(owner: bytes = b"synthetic-owner") -> bytes:
    """Standard security handler R3 (RC4-128) with an EMPTY user password and an owner password:
    any reader opens it without a prompt (ClamAV too), but it is still encrypted. The O and U
    entries are computed per ISO 32000-1 algorithms 2, 3 and 5; the content is not encrypted, so
    a reader decrypting it sees noise. Synthetic values only."""
    digest = hashlib.md5((owner + _PASSWORD_PAD)[:32], usedforsecurity=False).digest()
    for _ in range(50):
        digest = hashlib.md5(digest, usedforsecurity=False).digest()
    o_value = _rc4_rounds(digest[:16], _PASSWORD_PAD)
    permissions = -3904
    key = hashlib.md5(
        _PASSWORD_PAD + o_value + struct.pack("<i", permissions) + _FILE_ID, usedforsecurity=False
    ).digest()
    for _ in range(50):
        key = hashlib.md5(key[:16], usedforsecurity=False).digest()
    u_value = _rc4_rounds(key[:16], hashlib.md5(_PASSWORD_PAD + _FILE_ID, usedforsecurity=False).digest())
    u_value += b"\x00" * 16
    encrypt = b"<< /Filter /Standard /V 2 /R 3 /Length 128 /P %d /O <%s> /U <%s> >>" % (
        permissions,
        o_value.hex().encode(),
        u_value.hex().encode(),
    )
    file_id = _FILE_ID.hex().encode()
    return text_pdf(extra_objects=[encrypt], trailer=b"/Encrypt 6 0 R /ID [<%s> <%s>] " % (file_id, file_id))


def decompression_bomb_pdf(size: int = 100 * 1024 * 1024) -> bytes:
    """A page content stream that inflates to ``size`` bytes of spaces (~1000:1)."""
    compressor = zlib.compressobj(9)
    chunk = b" " * (1024 * 1024)
    body = b"".join(compressor.compress(chunk) for _ in range(size // len(chunk))) + compressor.flush()
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R "
        b"/Resources << /Font << /F1 5 0 R >> >> >>",
        stream(body, b"/Filter /FlateDecode "),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    return pdf(objects)


def object_stream_bomb_pdf(entries: int = 1_000_000) -> bytes:
    """A compressed cross-reference stream declaring a million compressed objects (7 MB of xref
    rows in ~10 KB): the object table, not the content, is the bomb."""
    out = io.BytesIO()
    out.write(b"%PDF-1.7\n")
    content = b"BT /F1 12 Tf 72 720 Td (synthetic) Tj ET"
    bodies = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R "
        b"/Resources << /Font << /F1 5 0 R >> >> >>",
        stream(content),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        stream(b"0 0", b"/Type /ObjStm /N 1 /First 4 "),
    ]
    offsets = []
    for number, body in enumerate(bodies, 1):
        offsets.append(out.tell())
        out.write(b"%d 0 obj\n" % number + body + b"\nendobj\n")
    xref_number = len(bodies) + 1
    xref_offset = out.tell()
    rows = [struct.pack(">BIH", 0, 0, 65535)]
    rows += [struct.pack(">BIH", 1, offset, 0) for offset in offsets]
    rows.append(struct.pack(">BIH", 1, xref_offset, 0))
    rows += [struct.pack(">BIH", 2, len(bodies), index % 65536) for index in range(entries)]
    data = zlib.compress(b"".join(rows), 9)
    size = len(rows)
    out.write(
        b"%d 0 obj\n" % xref_number
        + stream(data, b"/Type /XRef /Size %d /W [1 4 2] /Root 1 0 R /Filter /FlateDecode " % size)
        + b"\nendobj\nstartxref\n%d\n%%%%EOF\n" % xref_offset
    )
    return out.getvalue()


def deep_nesting_pdf(depth: int = 10_000) -> bytes:
    """An OpenAction whose /Next chain nests ``depth`` action dictionaries."""
    chain = b"<< /S /Named /N /NextPage /Next " * depth + b"null" + b" >>" * depth
    return text_pdf(catalog_extra=b"/OpenAction " + chain + b" ")


def many_pages_pdf(pages: int) -> bytes:
    kids = b" ".join(b"%d 0 R" % (5 + i) for i in range(pages))
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [" + kids + b"] /Count %d >>" % pages,
        stream(b"BT /F1 12 Tf 72 720 Td (page) Tj ET"),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    objects += [
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 3 0 R "
        b"/Resources << /Font << /F1 4 0 R >> >> >>"
    ] * pages
    return pdf(objects)


def appearance_only_pdf(text: str = "Approved by reviewer") -> bytes:
    """A FreeText annotation whose text exists only in its appearance stream (no /Contents)."""
    appearance = stream(
        b"BT /F1 10 Tf 2 2 Td (" + _escape(text) + b") Tj ET",
        b"/Type /XObject /Subtype /Form /BBox [0 0 200 20] /Resources << /Font << /F1 5 0 R >> >> ",
    )
    return text_pdf(
        page_extra=b"/Annots [6 0 R]",
        extra_objects=[
            b"<< /Type /Annot /Subtype /FreeText /Rect [0 0 200 20] /DA (/F1 10 Tf) /AP << /N 7 0 R >> >>",
            appearance,
        ],
    )


def annotation_pdf(note: str) -> bytes:
    return text_pdf(
        page_extra=b"/Annots [6 0 R]",
        extra_objects=[
            b"<< /Type /Annot /Subtype /Text /Rect [0 0 10 10] /Contents (" + _escape(note) + b") >>"
        ],
    )


def scanned_pdf(width: int, height: int, grey: bytes) -> bytes:
    """One page without a text layer: a Flate-compressed 8-bit grey image XObject."""
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %d %d] /Contents 4 0 R "
        b"/Resources << /XObject << /Im1 5 0 R >> >> >>" % (width, height),
        stream(b"q %d 0 0 %d 0 0 cm /Im1 Do Q" % (width, height)),
        stream(
            zlib.compress(grey),
            b"/Type /XObject /Subtype /Image /Width %d /Height %d /ColorSpace /DeviceGray "
            b"/BitsPerComponent 8 /Filter /FlateDecode " % (width, height),
        ),
    ]
    return pdf(objects)


def screenshot_on_text_pdf(text: str = TEST_PAN_SPACED) -> bytes:
    """A page with a text layer that also draws an image (a screenshot) holding ``text``: OCR does
    not run on pages with text, so the image must be listed as not read."""
    width, height, grey = render(text)
    image = stream(
        zlib.compress(grey),
        b"/Type /XObject /Subtype /Image /Width %d /Height %d /ColorSpace /DeviceGray "
        b"/BitsPerComponent 8 /Filter /FlateDecode " % (width, height),
    )
    return text_pdf(
        "Screenshot of the payment page follows.",
        page_extra=b"/Resources << /Font << /F1 5 0 R >> /XObject << /Im1 6 0 R >> >> ",
        extra_objects=[image],
    ).replace(b"/Resources << /Font << /F1 5 0 R >> >> /Resources", b"/Resources", 1)


def inline_image_pdf() -> bytes:
    content = (
        b"BT /F1 12 Tf 72 720 Td (Inline image follows) Tj ET q 8 0 0 8 0 0 cm BI /W 8 /H 1 /BPC 8 /CS /G ID "
    )
    content += b"\x00" * 8 + b" EI Q"
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R "
        b"/Resources << /Font << /F1 5 0 R >> >> >>",
        stream(content),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    return pdf(objects)


# ---------- OOXML ----------

_CT = "application/vnd.openxmlformats-officedocument"
MAIN = {
    "docx": ("word/document.xml", f"{_CT}.wordprocessingml.document.main+xml"),
    "xlsx": ("xl/workbook.xml", f"{_CT}.spreadsheetml.sheet.main+xml"),
    "pptx": ("ppt/presentation.xml", f"{_CT}.presentationml.presentation.main+xml"),
}
DOCX_TYPE = f"{_CT}.wordprocessingml.document"
XLSX_TYPE = f"{_CT}.spreadsheetml.sheet"
PPTX_TYPE = f"{_CT}.presentationml.presentation"
W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
S = 'xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"'
P = 'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"'
REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"


def content_types(kind: str, extra: str = "") -> bytes:
    part, main = MAIN[kind]
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Default Extension="png" ContentType="image/png"/>'
        '<Default Extension="jpeg" ContentType="image/jpeg"/>'
        '<Default Extension="emf" ContentType="image/x-emf"/>'
        '<Default Extension="svg" ContentType="image/svg+xml"/>'
        '<Default Extension="docx" ContentType="application/vnd.openxmlformats-officedocument.'
        'wordprocessingml.document"/>'
        f'<Override PartName="/{part}" ContentType="{main}"/>{extra}</Types>'
    ).encode()


def package(entries: list[tuple[str, bytes]]) -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries:
            archive.writestr(
                zipfile.ZipInfo(name, date_time=(2026, 12, 10, 0, 0, 0)), data, zipfile.ZIP_DEFLATED
            )
    return buffer.getvalue()


def _root_rels(kind: str) -> bytes:
    part = MAIN[kind][0]
    return (
        f'<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        f'<Relationship Id="rId1" Type="{REL}/officeDocument" Target="{part}"/></Relationships>'
    ).encode()


def docx(
    body: str,
    *,
    extra: list[tuple[str, bytes]] | None = None,
    types_extra: str = "",
    document: bytes | None = None,
) -> bytes:
    xml = document or (f'<?xml version="1.0"?><w:document {W}><w:body>{body}</w:body></w:document>').encode()
    return package(
        [
            ("[Content_Types].xml", content_types("docx", types_extra)),
            ("_rels/.rels", _root_rels("docx")),
            ("word/document.xml", xml),
            *(extra or []),
        ]
    )


def paragraph(text: str, run_properties: str = "") -> str:
    return f"<w:p><w:r>{run_properties}<w:t>{text}</w:t></w:r></w:p>"


def docx_comment(text: str) -> bytes:
    comment = f'<w:comment w:id="0" w:author="Reviewer">{paragraph(text)}</w:comment>'
    comments = f'<?xml version="1.0"?><w:comments {W}>{comment}</w:comments>'
    return docx(paragraph("Policy reviewed."), extra=[("word/comments.xml", comments.encode())])


def docx_hidden(text: str) -> bytes:
    return docx(paragraph("Visible text.") + paragraph(text, "<w:rPr><w:vanish/></w:rPr>"))


def docx_template_injection(target: str) -> bytes:
    rels = (
        '<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        f'<Relationship Id="rId1" Type="{REL}/attachedTemplate" Target="{target}" TargetMode="External"/>'
        "</Relationships>"
    ).encode()
    settings = (
        f'<?xml version="1.0"?><w:settings {W}><w:attachedTemplate r:id="rId1" xmlns:r="{REL}"/></w:settings>'
    )
    return docx(
        paragraph("Quarterly access review."),
        extra=[("word/settings.xml", settings.encode()), ("word/_rels/settings.xml.rels", rels)],
    )


def docx_dde(command: str) -> bytes:
    field = (
        '<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r>'
        f'<w:r><w:instrText xml:space="preserve"> DDEAUTO {command} </w:instrText></w:r>'
        '<w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>'
    )
    return docx(paragraph("Report.") + field)


def xlsx(sheets: list[tuple[str, str, list[list[str]]]], *, shared: list[str] | None = None) -> bytes:
    """Sheets as (name, state, rows of inline strings)."""
    overrides = "".join(
        f'<Override PartName="/xl/worksheets/sheet{i}.xml" ContentType="{_CT}.spreadsheetml.worksheet+xml"/>'
        for i in range(1, len(sheets) + 1)
    )
    workbook = (
        f'<?xml version="1.0"?><workbook {S} xmlns:r="{REL}"><sheets>'
        + "".join(
            f'<sheet name="{name}" sheetId="{i}" state="{state}" r:id="rId{i}"/>'
            for i, (name, state, _rows) in enumerate(sheets, 1)
        )
        + "</sheets></workbook>"
    )
    rels = (
        '<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        + "".join(
            f'<Relationship Id="rId{i}" Type="{REL}/worksheet" Target="worksheets/sheet{i}.xml"/>'
            for i in range(1, len(sheets) + 1)
        )
        + "</Relationships>"
    )
    entries = [
        ("[Content_Types].xml", content_types("xlsx", overrides)),
        ("_rels/.rels", _root_rels("xlsx")),
        ("xl/workbook.xml", workbook.encode()),
        ("xl/_rels/workbook.xml.rels", rels.encode()),
    ]
    for i, (_name, _state, rows) in enumerate(sheets, 1):
        cells = "".join(
            f'<row r="{r}">'
            + "".join(
                f'<c r="{chr(65 + c)}{r}" t="inlineStr"><is><t>{value}</t></is></c>'
                for c, value in enumerate(row)
            )
            + "</row>"
            for r, row in enumerate(rows, 1)
        )
        entries.append(
            (
                f"xl/worksheets/sheet{i}.xml",
                f'<?xml version="1.0"?><worksheet {S}><sheetData>{cells}</sheetData></worksheet>'.encode(),
            )
        )
    if shared is not None:
        strings = "".join(f"<si><t>{value}</t></si>" for value in shared)
        entries.append(("xl/sharedStrings.xml", f'<?xml version="1.0"?><sst {S}>{strings}</sst>'.encode()))
        shared_type = f"{_CT}.spreadsheetml.sharedStrings+xml"
        override = f'<Override PartName="/xl/sharedStrings.xml" ContentType="{shared_type}"/>'
        entries[0] = ("[Content_Types].xml", content_types("xlsx", overrides + override))
    return package(entries)


def _shape(text: str) -> str:
    run = f"<a:p><a:r><a:t>{text}</a:t></a:r></a:p>"
    return f"<p:cSld><p:spTree><p:sp><p:txBody>{run}</p:txBody></p:sp></p:spTree></p:cSld>"


def pptx(slide_text: str, notes: str = "") -> bytes:
    slide = f'<?xml version="1.0"?><p:sld {P}>{_shape(slide_text)}</p:sld>'
    entries = [
        ("[Content_Types].xml", content_types("pptx")),
        ("_rels/.rels", _root_rels("pptx")),
        ("ppt/presentation.xml", f'<?xml version="1.0"?><p:presentation {P}/>'.encode()),
        ("ppt/slides/slide1.xml", slide.encode()),
    ]
    if notes:
        entries.append(
            (
                "ppt/notesSlides/notesSlide1.xml",
                f'<?xml version="1.0"?><p:notes {P}>{_shape(notes)}</p:notes>'.encode(),
            )
        )
    return package(entries)


# ---------- Images ----------

# A 5x7 bitmap font: only the glyphs Tesseract reads reliably in this blocky form (the synthetic
# test PAN 4111 1111 1111 1111 uses "4", "1" and space).
FONT = {
    "1": ["00100", "01100", "00100", "00100", "00100", "00100", "01110"],
    "4": ["00010", "00110", "01010", "10010", "11111", "00010", "00010"],
    " ": ["00000"] * 7,
}


def render(text: str, scale: int = 8, margin: int = 40) -> tuple[int, int, bytes]:
    """``text`` as 8-bit grey pixels (black on white): (width, height, pixels)."""
    advance = 6 * scale
    width, height = 2 * margin + advance * len(text), 2 * margin + 7 * scale
    rows = [bytearray(b"\xff" * width) for _ in range(height)]
    for index, char in enumerate(text):
        for y, line in enumerate(FONT[char]):
            for x, bit in enumerate(line):
                if bit == "1":
                    left = margin + index * advance + x * scale
                    for dy in range(scale):
                        rows[margin + y * scale + dy][left : left + scale] = b"\x00" * scale
    return width, height, b"".join(bytes(row) for row in rows)


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def png(width: int, height: int, grey: bytes | None = None) -> bytes:
    """An 8-bit grey PNG; without pixels, a valid header whose IDAT holds one empty row."""
    if grey is None:
        raw = b"\x00" + b"\xff" * min(width, 64)
    else:
        raw = b"".join(b"\x00" + grey[y * width : (y + 1) * width] for y in range(height))
    return (
        b"\x89PNG\r\n\x1a\n"
        + _chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 0, 0, 0, 0))
        + _chunk(b"IDAT", zlib.compress(raw))
        + _chunk(b"IEND", b"")
    )


def pan_png(text: str = TEST_PAN_SPACED) -> bytes:
    width, height, grey = render(text)
    return png(width, height, grey)


def tiff(width: int, height: int) -> bytes:
    """A little-endian TIFF whose single IFD declares ``width`` x ``height`` 8-bit grey."""
    entries = [
        (256, 4, 1, width),
        (257, 4, 1, height),
        (258, 3, 1, 8),
        (259, 3, 1, 1),
        (262, 3, 1, 1),
        (273, 4, 1, 8),
        (277, 3, 1, 1),
        (279, 4, 1, 1),
    ]
    ifd = struct.pack("<H", len(entries))
    for tag, kind, count, value in entries:
        ifd += struct.pack("<HHI", tag, kind, count) + (
            struct.pack("<HH", value, 0) if kind == 3 else struct.pack("<I", value)
        )
    ifd += struct.pack("<I", 0)
    return b"II*\x00" + struct.pack("<I", 12) + b"\xff\x00\x00\x00" + ifd


def truncated_jpeg() -> bytes:
    """SOI, a JFIF APP0 and a frame header, cut off before any scan data."""
    app0 = b"\xff\xe0" + struct.pack(">H", 16) + b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
    sof = b"\xff\xc0" + struct.pack(">HBHHB", 11, 8, 64, 64, 1) + b"\x01\x11\x00"
    return b"\xff\xd8" + app0 + sof


def emf_media_docx() -> bytes:
    """A DOCX with an EMF picture (not read: it must be listed in coverage:unread)."""
    emf = b"\x01\x00\x00\x00" + b"\x00" * 36 + b" EMF" + b"\x00" * 64  # synthetic header bytes
    return docx(paragraph("Network diagram below."), extra=[("word/media/image1.emf", emf)])


def svg_media_docx(text: str) -> bytes:
    svg = (
        '<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg" width="200" height="20">'
        f'<text x="0" y="15">{text}</text></svg>'
    ).encode()
    return docx(paragraph("Diagram below."), extra=[("word/media/image1.svg", svg)])


def docvar_docx(value: str) -> bytes:
    settings = (
        f'<?xml version="1.0"?><w:settings {W}><w:docVars>'
        f'<w:docVar w:name="card" w:val="{value}"/></w:docVars></w:settings>'
    )
    return docx(paragraph("Body."), extra=[("word/settings.xml", settings.encode())])


SVG_DATA_PAYLOAD = (
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGP4DwABAQEAW0JZ3QAAAABJRU5ErkJggg=="
)


def svg_links_docx() -> bytes:
    """An SVG with an embedded data-URI raster and an external link (neither decoded nor fetched)."""
    svg = (
        '<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg" '
        'xmlns:xlink="http://www.w3.org/1999/xlink" width="200" height="40">'
        f'<image href="data:image/png;base64,{SVG_DATA_PAYLOAD}" width="1" height="1"/>'
        '<a xlink:href="https://example.invalid/svg-beacon"><text x="0" y="30">Topology</text></a>'
        '<use href="#local-symbol"/></svg>'
    ).encode()
    return docx(paragraph("Diagram below."), extra=[("word/media/image1.svg", svg)])
