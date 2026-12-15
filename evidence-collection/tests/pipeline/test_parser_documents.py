"""PDF, OOXML, image and OCR handling (increment 1.5c-2 local; ADR-0010; gate #28).

``parse_bytes`` tests exercise the extraction logic directly (including inputs the pinned clamd
stops first, so the parser's own checks are proven behind the scanner); ``run_sandboxed`` tests
go through the real child and, for OCR, the real Tesseract. All inputs are synthetic
(synthetic_docs.py). Tesseract tests are not run where Tesseract 5 is missing locally and FAIL
when ``CI`` is set.
"""

from __future__ import annotations

import io
import os
import sys
import time
import zipfile
import zlib
from pathlib import Path
from typing import Any

import pytest
from malicious_corpus import zip_of
from synthetic_docs import (
    DOCX_TYPE,
    PPTX_TYPE,
    SVG_DATA_PAYLOAD,
    TEST_PAN,
    TEST_PAN_SPACED,
    XLSX_TYPE,
    annotation_pdf,
    appearance_only_pdf,
    decompression_bomb_pdf,
    docvar_docx,
    docx,
    docx_dde,
    docx_hidden,
    docx_template_injection,
    embedded_file_pdf,
    emf_media_docx,
    inline_image_pdf,
    javascript_pdf,
    launch_pdf,
    many_pages_pdf,
    owner_password_pdf,
    package,
    pan_png,
    paragraph,
    pdf,
    png,
    pptx,
    render,
    scanned_pdf,
    screenshot_on_text_pdf,
    stream,
    svg_links_docx,
    svg_media_docx,
    text_pdf,
    tiff,
    truncated_jpeg,
    uri_pdf,
    xlsx,
)

from psc_evidence.pipeline import images, workfiles
from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import _ERROR as _ERROR_PATTERN
from psc_evidence.pipeline.ocr import OcrConfig, OcrImage, OcrRejectedError, Tesseract, recognise_all
from psc_evidence.pipeline.parser import (
    PARSER_VERSION,
    TRUNCATED,
    Context,
    ParseRejectedError,
    parse_bytes,
    run_sandboxed,
    truncate,
)

DEFAULTS = ParserLimits()
PDF = "application/pdf"


def _units(data: bytes, content_type: str, limits: ParserLimits = DEFAULTS) -> dict[str, Any]:
    doc = parse_bytes(data, content_type, limits)
    return {unit["name"]: unit["content"] for unit in doc["units"]}


def _rejected(data: bytes, content_type: str, limits: ParserLimits = DEFAULTS) -> str:
    with pytest.raises(ParseRejectedError) as rejected:
        parse_bytes(data, content_type, limits)
    return rejected.value.reason


@pytest.fixture(scope="module")
def tesseract() -> Tesseract:
    engine = Tesseract(OcrConfig())
    if engine.version() is None:
        if os.environ.get("CI"):
            pytest.fail("Tesseract 5 with eng is required in CI (installed by the workflow)")
        pytest.skip("Tesseract 5 not installed locally (brew install tesseract); required in CI")
    return engine


def test_parser_version_is_bumped() -> None:
    assert PARSER_VERSION == "psc-parser-1.2.0"  # 1.5d: OCR of supplementary PDF images


# ---------- PDF ----------


def test_pdf_text_annotations_and_actions_are_units() -> None:
    units = _units(annotation_pdf(f"card {TEST_PAN}"), PDF)
    assert units["page-1"] == "control evidence: firewall rule review completed"
    assert TEST_PAN in units["page-1:annotations"]  # DLP sees it (redacted at the DLP stage)
    js = _units(javascript_pdf(), PDF)["actions"]
    assert "OpenAction: JavaScript JS=app.alert('synthetic')" in js
    assert "exportDataObject" in js
    assert "URI=https://example.invalid/beacon" in _units(uri_pdf(), PDF)["actions"]
    assert "Launch Win=cmd.exe /c calc" in _units(launch_pdf(), PDF)["actions"]


def test_pdf_embedded_files_use_the_kind_dispatch() -> None:
    units = _units(embedded_file_pdf("notes.txt", f"card {TEST_PAN}\n".encode()), PDF)
    assert units["notes.txt"] == f"card {TEST_PAN}\n"
    assert _rejected(embedded_file_pdf("tool.exe", b"MZ synthetic"), PDF) == codes.UNSUPPORTED_TYPE
    assert _rejected(embedded_file_pdf("../x.txt", b"x\n"), PDF) == codes.UNSAFE_PATH
    nested = embedded_file_pdf("inner.pdf", embedded_file_pdf("deep.pdf", text_pdf()))
    assert _rejected(nested, PDF) == codes.ARCHIVE_TOO_DEEP  # depth 3 > archive_max_depth


def test_pdf_limits() -> None:
    assert _rejected(owner_password_pdf(), PDF) == codes.PDF_ENCRYPTED  # never decrypted
    assert _rejected(decompression_bomb_pdf(), PDF) == codes.COMPRESSION_RATIO
    small_budget = ParserLimits(pdf_max_stream_bytes=1024 * 1024, pdf_max_decoded_bytes=2 * 1024 * 1024)
    pages = many_pages_pdf(1)
    assert _units(pages, PDF, small_budget)["page-1"] == "page"
    assert _rejected(decompression_bomb_pdf(3 * 1024 * 1024), PDF, small_budget) == codes.COMPRESSION_RATIO
    assert len(_units(many_pages_pdf(2000), PDF)) == 2000
    assert _rejected(many_pages_pdf(2001), PDF) == codes.PDF_TOO_MANY_PAGES
    assert _rejected(many_pages_pdf(11), PDF, ParserLimits(pdf_max_pages=10)) == codes.PDF_TOO_MANY_PAGES


def test_pdf_decoded_total_budget() -> None:
    # Ten pages with their own 1 MiB content streams: each under the per-stream cap, together
    # over the running total.
    raw = b"BT /F1 12 Tf 72 720 Td (x) Tj ET" + b" " * (1024 * 1024)
    pages = 10
    kids = b" ".join(b"%d 0 R" % (4 + i) for i in range(pages))
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [" + kids + b"] /Count %d >>" % pages,
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    objects += [
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents %d 0 R "
        b"/Resources << /Font << /F1 3 0 R >> >> >>" % (4 + pages + i)
        for i in range(pages)
    ]
    objects += [stream(zlib.compress(raw), b"/Filter /FlateDecode ") for _ in range(pages)]
    limits = ParserLimits(pdf_max_stream_bytes=2 * 1024 * 1024, pdf_max_decoded_bytes=5 * 1024 * 1024)
    assert _rejected(pdf(objects), PDF, limits) == codes.ARCHIVE_TOO_LARGE
    assert len(_units(pdf(objects), PDF)) == pages


def test_pdf_polyglots_and_malformed() -> None:
    assert _rejected(text_pdf() + zip_of([("a.txt", b"x\n")]), PDF) == codes.POLYGLOT
    assert _rejected(text_pdf() + b"trailing", PDF) == codes.POLYGLOT
    assert _rejected(b"junk" + text_pdf(), PDF) == codes.POLYGLOT
    assert _rejected(b"not a pdf", PDF) == codes.TYPE_MISMATCH
    assert _rejected(b"%PDF-1.7\n%%EOF\n", PDF) == codes.PDF_MALFORMED


def test_pdf_xfa_goes_through_the_hardened_xml_path() -> None:
    xfa = stream(b'<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><xdp>&e;</xdp>')
    data = text_pdf(catalog_extra=b"/AcroForm << /Fields [] /XFA 6 0 R >> ", extra_objects=[xfa])
    assert _rejected(data, PDF) == codes.XML_DOCTYPE
    good = text_pdf(
        catalog_extra=b"/AcroForm << /Fields [] /XFA 6 0 R >> ",
        extra_objects=[stream(b"<xdp><v>x</v></xdp>")],
    )
    assert _units(good, PDF)["xfa"] == [{"xdp/v": "x"}]


def test_pdf_form_fields_and_outline() -> None:
    data = text_pdf(
        catalog_extra=b"/AcroForm << /Fields [6 0 R] >> /Outlines 7 0 R ",
        extra_objects=[
            b"<< /FT /Tx /T (card) /V (" + TEST_PAN.encode() + b") >>",
            b"<< /Type /Outlines /First 8 0 R /Last 8 0 R /Count 1 >>",
            b"<< /Title (Scope) /Parent 7 0 R /A << /S /URI /URI (https://example.invalid/o) >> >>",
        ],
    )
    units = _units(data, PDF)
    assert units["form-fields"] == f"card: V={TEST_PAN}"
    assert units["outline"] == "Scope"
    assert "outline Scope: URI URI=https://example.invalid/o" in units["actions"]


def test_scanned_page_is_exported_for_ocr() -> None:
    width, height, grey = render("41")
    context = Context(DEFAULTS)
    doc = parse_bytes(scanned_pdf(width, height, grey), PDF, DEFAULTS, context)
    assert doc["units"] == []
    assert context.images == [{"file": "img-0001.pnm", "unit": "ocr:page-1"}]


def test_pdf_runs_in_the_sandbox_without_subprocesses() -> None:
    result = run_sandboxed(javascript_pdf(), PDF, DEFAULTS)
    assert result.reason is None and result.output is not None
    assert b"OpenAction: JavaScript" in result.output


# ---------- OOXML ----------


def test_docx_hidden_deleted_field_and_comment_text() -> None:
    assert TEST_PAN in _units(docx_hidden(TEST_PAN), DOCX_TYPE)["word/document.xml"]
    deleted = docx(f"<w:p><w:del><w:r><w:delText>{TEST_PAN}</w:delText></w:r></w:del></w:p>")
    assert TEST_PAN in _units(deleted, DOCX_TYPE)["word/document.xml"]
    # Behind the scanner (clamd stops DDEAUTO by signature): extracted as text, never evaluated.
    dde = _units(docx_dde("cmd.exe /c calc"), DOCX_TYPE)["word/document.xml"]
    assert "DDEAUTO cmd.exe /c calc" in dde
    simple = docx('<w:p><w:fldSimple w:instr="INCLUDETEXT http://example.invalid/x"/></w:p>')
    assert "INCLUDETEXT http://example.invalid/x" in _units(simple, DOCX_TYPE)["word/document.xml"]


def test_a_renamed_namespace_prefix_hides_nothing() -> None:
    document = (
        b'<?xml version="1.0"?><zz:document xmlns:zz="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
        b"<zz:body><zz:p><zz:r><zz:t>" + TEST_PAN.encode() + b"</zz:t></zz:r></zz:p></zz:body></zz:document>"
    )
    assert TEST_PAN in _units(docx("", document=document), DOCX_TYPE)["word/document.xml"]


def test_external_relationships_are_listed_not_fetched() -> None:
    units = _units(docx_template_injection("https://example.invalid/t.dotm"), DOCX_TYPE)
    assert units["external-relationships"] == (
        "word/_rels/settings.xml.rels: attachedTemplate -> https://example.invalid/t.dotm"
    )


def test_macros_legacy_and_wrong_kinds_are_refused() -> None:
    vba = docx(paragraph("x"), extra=[("word/vbaProject.bin", b"synthetic")])
    assert _rejected(vba, DOCX_TYPE) == codes.MACRO_CONTENT
    macro_type = docx(
        paragraph("x"),
        types_extra='<Override PartName="/word/x.xml" '
        'ContentType="application/vnd.ms-word.document.macroEnabled.main+xml"/>',
    )
    assert _rejected(macro_type, DOCX_TYPE) == codes.MACRO_CONTENT
    xl4 = package([("[Content_Types].xml", b""), ("xl/macrosheets/sheet1.xml", b"<x/>")])
    assert _rejected(xl4, XLSX_TYPE) == codes.MACRO_CONTENT
    activex = docx(paragraph("x"), extra=[("word/activeX/activeX1.xml", b"<x/>")])
    assert _rejected(activex, DOCX_TYPE) == codes.MACRO_CONTENT
    ole = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1" + b"\x00" * 504
    assert _rejected(ole, DOCX_TYPE) == codes.UNSUPPORTED_TYPE
    assert _rejected(docx(paragraph("x")), PPTX_TYPE) == codes.TYPE_MISMATCH
    no_types = package([("word/document.xml", b"<w:document xmlns:w='w'/>")])
    assert _rejected(no_types, DOCX_TYPE) == codes.OOXML_MALFORMED
    ole_object = docx(paragraph("x"), extra=[("word/embeddings/oleObject1.bin", ole)])
    assert _rejected(ole_object, DOCX_TYPE) == codes.UNSUPPORTED_TYPE


def test_xlsx_every_sheet_shared_strings_formulas_and_names() -> None:
    data = xlsx(
        [("Summary", "visible", [["control", "status"]]), ("Cards", "veryHidden", [["pan", TEST_PAN]])]
    )
    units = _units(data, XLSX_TYPE)
    assert units["xl/worksheets/sheet1.xml"] == [["control", "status"]]
    assert units["xl/worksheets/sheet2.xml"] == [["pan", TEST_PAN]]
    assert "sheet: Cards (veryHidden)" in units["xl/workbook.xml"]
    sheet = (
        b'<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
        b'<sheetData><row r="1"><c r="A1" t="s"><v>0</v></c><c r="C1"><f>SUM(A2:A9)</f><v>3</v></c></row>'
        b"</sheetData></worksheet>"
    )
    base = xlsx([("S", "visible", [])], shared=["shared value"])
    entries = _rewrite(base, {"xl/worksheets/sheet1.xml": sheet})
    units = _units(entries, XLSX_TYPE)
    assert units["xl/worksheets/sheet1.xml"] == [["shared value", "", "3"]]
    assert units["xl/worksheets/sheet1.xml:formulas"] == "C1\t=SUM(A2:A9)"
    bad = _rewrite(base, {"xl/worksheets/sheet1.xml": sheet.replace(b"<v>0</v>", b"<v>7</v>")})
    assert _rejected(bad, XLSX_TYPE) == codes.OOXML_MALFORMED


def _rewrite(data: bytes, parts: dict[str, bytes]) -> bytes:
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        entries = [(name, parts.get(name, archive.read(name))) for name in archive.namelist()]
    return package(entries)


def test_pptx_slides_and_notes() -> None:
    units = _units(pptx("Slide text", f"speaker {TEST_PAN}"), PPTX_TYPE)
    assert units["ppt/slides/slide1.xml"] == "Slide text"
    assert units["ppt/notesSlides/notesSlide1.xml"] == f"speaker {TEST_PAN}"


def test_ooxml_embedded_documents_and_media() -> None:
    inner = docx(paragraph(f"inner {TEST_PAN}"))
    outer = docx(
        paragraph("outer"), extra=[("word/embeddings/Doc1.docx", inner), ("word/media/image1.png", pan_png())]
    )
    context = Context(DEFAULTS)
    doc = parse_bytes(outer, DOCX_TYPE, DEFAULTS, context)
    names = {unit["name"]: unit["content"] for unit in doc["units"]}
    assert names["word/embeddings/Doc1.docx/word/document.xml"] == f"inner {TEST_PAN}"
    assert context.images == [{"file": "img-0001.png", "unit": "ocr:word/media/image1.png"}]


def test_ooxml_xml_parts_are_hardened() -> None:
    doctype = docx("", document=b'<!DOCTYPE d [<!ENTITY a "b">]><w:document xmlns:w="w"/>')
    assert _rejected(doctype, DOCX_TYPE) == codes.XML_DOCTYPE
    deep = docx(
        "", document=b'<w:document xmlns:w="w">' + b"<w:p>" * 129 + b"</w:p>" * 129 + b"</w:document>"
    )
    assert _rejected(deep, DOCX_TYPE) == codes.XML_TOO_DEEP


# ---------- Images ----------


def test_image_headers() -> None:
    info = images.read(pan_png())
    assert info is not None and info.kind == "png" and info.pages == 1
    big = images.read(tiff(100_000, 100_000))
    assert big is not None and big.largest == 10_000_000_000
    assert images.read(truncated_jpeg()) is None
    assert images.read(b"P5\n2 2\n255\n\x00\x00\x00\x00") is not None
    assert images.read(b"P5\n2 2\n255\n\x00") is None  # short pixel data
    assert images.read(png(10, 10)[:-12]) is None  # no IEND


def test_image_limits_in_the_child() -> None:
    assert _rejected(png(100_000, 100_000), "image/png") == codes.IMAGE_TOO_LARGE
    assert _rejected(tiff(7_000, 7_000), "image/tiff") == codes.IMAGE_TOO_LARGE  # 49 MP
    assert _rejected(truncated_jpeg(), "image/jpeg") == codes.OCR_FAILED  # behind the scanner
    assert _rejected(pan_png(), "image/jpeg") == codes.TYPE_MISMATCH
    two = zip_of([("a.png", pan_png()), ("b.png", pan_png())])
    assert _rejected(two, "application/zip", ParserLimits(ocr_max_images=1)) == codes.OCR_FAILED


# ---------- OCR (parent) ----------


def test_ocr_unavailable_is_fail_closed(tmp_path: Path) -> None:
    result = run_sandboxed(
        pan_png(), "image/png", DEFAULTS, work_root=tmp_path, ocr=Tesseract(OcrConfig(binary=None))
    )
    assert result.reason == codes.OCR_UNAVAILABLE
    assert run_sandboxed(pan_png(), "image/png", DEFAULTS, work_root=tmp_path).reason == codes.OCR_UNAVAILABLE
    not_tesseract = Tesseract(OcrConfig(binary="/bin/echo"))
    assert not_tesseract.version() is None
    assert Tesseract(OcrConfig(binary="relative/tesseract")).version() is None


def _workdir(path: Path) -> int:
    return workfiles.open_directory(str(path))


def _rejection(exported: list[OcrImage], workdir: Path) -> str:
    fd = _workdir(workdir)
    try:
        with pytest.raises(OcrRejectedError) as rejected:
            recognise_all(exported, fd, DEFAULTS, None)
    finally:
        os.close(fd)
    return rejected.value.reason


def test_parent_rechecks_exported_files(tmp_path: Path) -> None:
    directory = tmp_path / "ocr"
    directory.mkdir()
    (directory / "img-0001.png").write_bytes(png(100_000, 100_000))
    image = [OcrImage("ocr:x", "img-0001.png")]
    assert _rejection(image, tmp_path) == codes.IMAGE_TOO_LARGE  # before any Tesseract run
    os.symlink(directory / "img-0001.png", directory / "img-0002.png")
    assert _rejection([OcrImage("ocr:x", "img-0002.png")], tmp_path) == codes.PARSE_OUTPUT_INVALID
    assert _rejection([OcrImage("ocr:x", "../img-0001.png")], tmp_path) == codes.PARSE_OUTPUT_INVALID


def test_parent_refuses_fifos_hard_links_and_a_symlinked_export_directory(tmp_path: Path) -> None:
    fifo_dir = tmp_path / "fifo"
    (fifo_dir / "ocr").mkdir(parents=True)
    os.mkfifo(fifo_dir / "ocr" / "img-0001.png")  # would block a plain open for reading
    assert _rejection([OcrImage("ocr:x", "img-0001.png")], fifo_dir) == codes.PARSE_OUTPUT_INVALID
    linked = tmp_path / "linked"
    (linked / "ocr").mkdir(parents=True)
    (tmp_path / "elsewhere.png").write_bytes(pan_png())
    os.link(tmp_path / "elsewhere.png", linked / "ocr" / "img-0001.png")
    assert _rejection([OcrImage("ocr:x", "img-0001.png")], linked) == codes.PARSE_OUTPUT_INVALID
    symlinked = tmp_path / "symlinked"
    symlinked.mkdir()
    (tmp_path / "real-ocr").mkdir()
    (tmp_path / "real-ocr" / "img-0001.png").write_bytes(pan_png())
    os.symlink(tmp_path / "real-ocr", symlinked / "ocr")
    assert _rejection([OcrImage("ocr:x", "img-0001.png")], symlinked) == codes.PARSE_OUTPUT_INVALID


def test_hostile_child_output_fifo_and_hard_link(tmp_path: Path) -> None:
    fifo = (sys.executable, "-I", "-c", "import os, sys; a=sys.argv; os.mkfifo(a[a.index('--out')+1])")
    started = time.monotonic()
    assert run_sandboxed(b"x", "text/plain", DEFAULTS, command=fifo, work_root=tmp_path).reason == (
        codes.PARSE_OUTPUT_INVALID
    )
    assert time.monotonic() - started < 30  # the parent never blocks on the FIFO
    target = tmp_path / "planted.json"
    target.write_text('{"document":{"format":"text","units":[]}}')
    script = f"import os, sys; a=sys.argv; os.link({str(target)!r}, a[a.index('--out')+1])"
    hard_link = (sys.executable, "-I", "-c", script)
    assert run_sandboxed(b"x", "text/plain", DEFAULTS, command=hard_link, work_root=tmp_path).reason == (
        codes.PARSE_OUTPUT_INVALID
    )


def _child_writing(files: dict[str, bytes], listing: str) -> tuple[str, ...]:
    script = (
        "import os, sys; a=sys.argv; out=a[a.index('--out')+1]; os.mkdir('ocr'); "
        + "".join(f"open('ocr/{name}','wb').write({data!r}); " for name, data in files.items())
        + 'open(out,\'w\').write(\'{"document":{"format":"image","units":[]},"ocr":'
        + listing
        + "}')"
    )
    return (sys.executable, "-I", "-c", script)


def test_hostile_child_ocr_listings_are_not_trusted(tmp_path: Path) -> None:
    traversal = _child_writing({}, '[{\\"file\\":\\"../../x.png\\",\\"unit\\":\\"ocr:x\\"}]')
    assert run_sandboxed(b"x", "image/png", DEFAULTS, command=traversal, work_root=tmp_path).reason == (
        codes.PARSE_OUTPUT_INVALID
    )
    bad_unit = _child_writing(
        {"img-0001.png": pan_png()}, '[{\\"file\\":\\"img-0001.png\\",\\"unit\\":\\"page-1\\"}]'
    )
    assert run_sandboxed(b"x", "image/png", DEFAULTS, command=bad_unit, work_root=tmp_path).reason == (
        codes.PARSE_OUTPUT_INVALID
    )
    huge = _child_writing(
        {"img-0001.png": png(100_000, 100_000)}, '[{\\"file\\":\\"img-0001.png\\",\\"unit\\":\\"ocr:x\\"}]'
    )
    assert run_sandboxed(b"x", "image/png", DEFAULTS, command=huge, work_root=tmp_path).reason == (
        codes.IMAGE_TOO_LARGE
    )


def test_ocr_reads_the_synthetic_pan(tesseract: Tesseract, tmp_path: Path) -> None:
    result = run_sandboxed(pan_png(), "image/png", DEFAULTS, work_root=tmp_path, ocr=tesseract)
    assert result.reason is None and result.output is not None
    assert result.ocr_version == tesseract.version()
    assert TEST_PAN_SPACED in result.output.decode()
    assert list(tmp_path.iterdir()) == []  # the work directory (with the exported image) is gone


def test_ocr_timeout_and_failures_refuse_the_document(tesseract: Tesseract, tmp_path: Path) -> None:
    quick = Tesseract(OcrConfig(binary=tesseract.config.binary, timeout_seconds=0.001))
    assert (
        run_sandboxed(pan_png(), "image/png", DEFAULTS, work_root=tmp_path, ocr=quick).reason
        == codes.OCR_FAILED
    )
    no_budget = Tesseract(OcrConfig(binary=tesseract.config.binary, total_seconds=0.0))
    assert run_sandboxed(pan_png(), "image/png", DEFAULTS, work_root=tmp_path, ocr=no_budget).reason == (
        codes.OCR_FAILED
    )
    missing_language = Tesseract(OcrConfig(binary=tesseract.config.binary, language="xx-synthetic"))
    assert missing_language.version() is None


def test_ocr_runs_with_a_minimal_environment(tesseract: Tesseract) -> None:
    env = tesseract._env()
    assert env["OMP_THREAD_LIMIT"] == "1"
    assert set(env) <= {"PATH", "OMP_THREAD_LIMIT", "LC_ALL", "TESSDATA_PREFIX"}


def test_envelope_ocr_member_is_validated() -> None:
    from psc_evidence.pipeline.stages import _ocr_version

    assert _ocr_version(None) is None
    assert _ocr_version({"tool": "tesseract", "version": "5.3.4"}) == "5.3.4"
    for bad in (
        {"tool": "other", "version": "5.3.4"},
        {"tool": "tesseract", "version": "4.1.1"},
        {"tool": "tesseract", "version": "5.3.4", "extra": 1},
        "tesseract",
    ):
        with pytest.raises(ValueError):
            _ocr_version(bad)


def test_unreadable_image_with_exit_code_zero_is_refused(tesseract: Tesseract, tmp_path: Path) -> None:
    # Limits raised so the 100k x 100k TIFF reaches Tesseract: Leptonica cannot allocate it and
    # Tesseract still exits 0 with no text. Its reported error must refuse the document.
    generous = ParserLimits(image_max_pixels=10**11, ocr_max_total_pixels=10**11)
    result = run_sandboxed(tiff(100_000, 100_000), "image/tiff", generous, work_root=tmp_path, ocr=tesseract)
    assert result.reason == codes.OCR_FAILED


# ---------- Review 1.5c-2a: truncation, coverage and attribute text ----------


def test_truncated_values_never_leave_a_pan_fragment() -> None:
    # The 4,096-character cut falls inside the PAN (shift 0-9) or just after it (10-14).
    for shift in range(0, 15):
        note = "n" * (4_096 - 10 - shift) + f" {TEST_PAN_SPACED} tail"
        annotations = _units(annotation_pdf(note), PDF)["page-1:annotations"]
        assert annotations.endswith(TRUNCATED)
        assert "1111" not in annotations and "4111" not in annotations
    assert truncate("x" * 10, 10) == "x" * 10
    assert truncate("word " * 3_000, 4_096).endswith(f"word {TRUNCATED}")


def test_unread_pdf_content_is_listed() -> None:
    shot = _units(screenshot_on_text_pdf(), PDF)
    assert shot["coverage:unread"] == "pdf image on a page with text, not read: page-1 (1)"
    inline = _units(inline_image_pdf(), PDF)
    assert inline["coverage:unread"] == "pdf inline image, not read: page-1 (1)"
    assert "coverage:unread" not in _units(text_pdf(), PDF)
    appearance = _units(appearance_only_pdf(), PDF)
    assert appearance["coverage:unread"] == (
        "pdf annotation appearance without /Contents, not read: page-1 FreeText"
    )
    assert "coverage:unread" not in _units(annotation_pdf("note"), PDF)  # has /Contents, no /AP


def test_unread_ooxml_parts_are_listed_and_svg_is_read() -> None:
    units = _units(emf_media_docx(), DOCX_TYPE)
    assert units["coverage:unread"] == "ooxml part not read: word/media/image1.emf (image/x-emf)"
    alt_chunk = docx(
        paragraph("x"),
        extra=[("word/afchunk.mht", b"MIME-Version: 1.0\r\n\r\nsynthetic")],
        types_extra='<Default Extension="mht" ContentType="message/rfc822"/>',
    )
    assert "word/afchunk.mht (message/rfc822)" in _units(alt_chunk, DOCX_TYPE)["coverage:unread"]
    untyped = docx(paragraph("x"), extra=[("word/notes.dat", b"synthetic")])
    assert "word/notes.dat (no content type)" in _units(untyped, DOCX_TYPE)["coverage:unread"]
    assert (
        _units(svg_media_docx(f"card {TEST_PAN}"), DOCX_TYPE)["word/media/image1.svg"] == f"card {TEST_PAN}"
    )
    svg_doctype = docx(
        paragraph("x"), extra=[("word/media/a.svg", b'<!DOCTYPE svg [<!ENTITY e "x">]><svg>&e;</svg>')]
    )
    assert _rejected(svg_doctype, DOCX_TYPE) == codes.XML_DOCTYPE


def test_attribute_held_text_is_extracted() -> None:
    assert TEST_PAN in _units(docvar_docx(TEST_PAN), DOCX_TYPE)["word/settings.xml"]
    form = docx(
        f'<w:p><w:r><w:fldChar w:fldCharType="begin"><w:ffData><w:ddList>'
        f'<w:listEntry w:val="{TEST_PAN}"/></w:ddList></w:ffData></w:fldChar></w:r></w:p>'
        f'<w:sdt><w:sdtPr><w:comboBox><w:listItem w:displayText="card" w:value="{TEST_PAN}"/>'
        f"</w:comboBox></w:sdtPr></w:sdt>"
    )
    text = _units(form, DOCX_TYPE)["word/document.xml"]
    assert text.count(TEST_PAN) == 2
    pivot = (
        b'<?xml version="1.0"?><pivotCacheDefinition xmlns="http://schemas.openxmlformats.org/'
        b'spreadsheetml/2006/main"><cacheFields><cacheField name="card"><sharedItems>'
        b'<s v="' + TEST_PAN.encode() + b'"/></sharedItems></cacheField></cacheFields></pivotCacheDefinition>'
    )
    data = xlsx([("S", "visible", [["a"]])])
    data = _rewrite(data, {})  # unchanged copy, then add the pivot cache part
    with_pivot = package([*_entries(data), ("xl/pivotCache/pivotCacheDefinition1.xml", pivot)])
    assert TEST_PAN in _units(with_pivot, XLSX_TYPE)["xl/pivotCache/pivotCacheDefinition1.xml"]


def _entries(data: bytes) -> list[tuple[str, bytes]]:
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        return [(name, archive.read(name)) for name in archive.namelist()]


def test_worksheets_are_found_by_content_type_and_ole_by_type() -> None:
    entries = dict(_entries(xlsx([("Cards", "hidden", [["pan", TEST_PAN]])])))
    sheet = entries.pop("xl/worksheets/sheet1.xml")
    moved = {**entries, "xl/elsewhere/data.xml": sheet}
    moved["[Content_Types].xml"] = moved["[Content_Types].xml"].replace(
        b"/xl/worksheets/sheet1.xml", b"/xl/elsewhere/data.xml"
    )
    assert _units(package(list(moved.items())), XLSX_TYPE)["xl/elsewhere/data.xml"] == [["pan", TEST_PAN]]
    ole = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1" + b"\x00" * 504
    outside = docx(paragraph("x"), extra=[("word/objects/thing.dat", ole)])
    assert _rejected(outside, DOCX_TYPE) == codes.UNSUPPORTED_TYPE  # by signature, not path
    typed = docx(
        paragraph("x"),
        extra=[("word/objects/thing.dat", b"synthetic")],
        types_extra='<Override PartName="/word/objects/thing.dat" '
        'ContentType="application/vnd.openxmlformats-officedocument.oleObject"/>',
    )
    assert _rejected(typed, DOCX_TYPE) == codes.UNSUPPORTED_TYPE  # by content type
    rels = (
        b'<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/'
        b'relationships"><Relationship Id="rId9" Type="http://schemas.openxmlformats.org/officeDocument/'
        b'2006/relationships/oleObject" Target="objects/thing.dat"/></Relationships>'
    )
    related = docx(
        paragraph("x"),
        extra=[("word/objects/thing.dat", b"synthetic"), ("word/_rels/document.xml.rels", rels)],
    )
    assert _rejected(related, DOCX_TYPE) == codes.UNSUPPORTED_TYPE  # by relationship type


def test_tesseract_error_pattern() -> None:
    from psc_evidence.pipeline.ocr import _ERROR

    for printed in (
        b"Error in pixReadMemTiff: tiff open failed",
        b"Error during processing.",
        b"libpng error: read error in memio_png_read_data",
    ):
        assert _ERROR.search(printed), printed
    for printed in (
        b"Estimating resolution as 534",
        b"Warning: Invalid resolution 0 dpi. Using 70 instead.",
        b"",
    ):
        assert not _ERROR.search(printed), printed


def test_normal_ocr_prints_no_error(tesseract: Tesseract) -> None:
    code, out, err = tesseract._run(["stdin", "stdout", "-l", "eng", "--psm", "3"], pan_png(), 60.0)
    assert code == 0 and TEST_PAN_SPACED.encode() in out
    assert not _ERROR_PATTERN.search(err), err[-500:]


# ---------- Re-review 1.5c-2a: N1-N4, N6 ----------


def test_svg_hrefs_are_listed_never_followed() -> None:
    units = _units(svg_links_docx(), DOCX_TYPE)
    assert units["word/media/image1.svg"] == "Topology"
    assert (
        units["external-relationships"]
        == "word/media/image1.svg: svg href -> https://example.invalid/svg-beacon"
    )
    assert units["coverage:unread"] == "svg data URI not read: word/media/image1.svg (image/png)"
    assert SVG_DATA_PAYLOAD not in str(units) and "local-symbol" not in str(units)


@pytest.mark.parametrize("separator", ["_", ",", ":", "\u2013", "\u2014", "-", " ", "."])
def test_truncation_drops_any_trailing_non_letters(separator: str) -> None:
    pan = separator.join(["4111", "1111", "1111", "1111"])
    for shift in range(0, 20):
        text = "word " * 10 + "n" * (40 - shift) + " card " + pan + " end"
        cut = truncate(text, 70)
        assert cut.endswith(TRUNCATED)
        kept = cut.removesuffix(TRUNCATED).rstrip()
        assert not kept or kept[-1].isalpha()
        assert "1111" not in cut and "4111" not in cut


def test_only_rels_folder_parts_with_the_relationships_type_are_relationships() -> None:
    external = (
        b'<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/'
        b'relationships"><Relationship Id="r1" Type="http://x/hyperlink" Target="https://example.invalid/r" '
        b'TargetMode="External"/></Relationships>'
    )
    outside = docx(paragraph("x"), extra=[("word/notes.rels", external)])
    units = _units(outside, DOCX_TYPE)
    # Not a relationship part (Office ignores it): read as an ordinary XML part (no text here).
    assert units == {"word/document.xml": "x"}
    retyped = docx(
        paragraph("x"),
        extra=[("word/_rels/settings.xml.rels", external)],
        types_extra='<Override PartName="/word/_rels/settings.xml.rels" ContentType="text/plain"/>',
    )
    units = _units(retyped, DOCX_TYPE)
    assert "external-relationships" not in units
    assert "https://example.invalid/r" in units["word/_rels/settings.xml.rels"]  # read as text
    proper = docx(paragraph("x"), extra=[("word/_rels/settings.xml.rels", external)])
    assert "https://example.invalid/r" in _units(proper, DOCX_TYPE)["external-relationships"]


def test_shared_string_expansion_is_budgeted() -> None:
    rows = "".join(f'<row r="{r}"><c r="A{r}" t="s"><v>0</v></c></row>' for r in range(1, 201))
    sheet = (
        '<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
        f"<sheetData>{rows}</sheetData></worksheet>"
    ).encode()
    data = _rewrite(xlsx([("S", "visible", [])], shared=["x" * 1_000]), {"xl/worksheets/sheet1.xml": sheet})
    assert len(_units(data, XLSX_TYPE)["xl/worksheets/sheet1.xml"]) == 200
    small = ParserLimits(ooxml_max_resolved_bytes=100_000)
    assert _rejected(data, XLSX_TYPE, small) == codes.ARCHIVE_TOO_LARGE


def test_work_root_must_be_a_private_directory(tmp_path: Path) -> None:
    loose = tmp_path / "loose"
    loose.mkdir(mode=0o755)
    loose.chmod(0o755)
    with pytest.raises(RuntimeError):
        run_sandboxed(b"x\n", "text/plain", DEFAULTS, work_root=loose)
    target = tmp_path / "target"
    target.mkdir(mode=0o700)
    link = tmp_path / "link"
    link.symlink_to(target)
    with pytest.raises(RuntimeError):
        run_sandboxed(b"x\n", "text/plain", DEFAULTS, work_root=link)
    fresh = tmp_path / "fresh" / "root"
    assert run_sandboxed(b"x\n", "text/plain", DEFAULTS, work_root=fresh).reason is None
    assert (fresh.stat().st_mode & 0o777) == 0o700 and list(fresh.iterdir()) == []


def test_child_runs_in_its_work_directory_with_a_relative_output(tmp_path: Path) -> None:
    script = (
        "import os, sys, json; a=sys.argv; out=a[a.index('--out')+1]; "
        "ok = out == 'out.json' and os.path.basename(os.getcwd()).startswith('psc-parse-'); "
        "open(out,'w').write(json.dumps({'document':{'format':'text','units':[{'name':'','format':'text',"
        "'content':'ok' if ok else 'bad'}]}}))"
    )
    command = (sys.executable, "-I", "-c", script)
    result = run_sandboxed(b"x\n", "text/plain", DEFAULTS, command=command, work_root=tmp_path / "w")
    assert result.output is not None and b"ok" in result.output and b"bad" not in result.output
