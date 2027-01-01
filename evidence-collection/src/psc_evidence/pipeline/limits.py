"""Limits and reason codes of the pipeline (ADR-0010; release gate #28).

Every rejection carries one of these machine codes; Core stores the code, never content.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass

MIB = 1024 * 1024

# The published upload limit: createUpload accepts sizeBytes up to 209,715,200 (200 MiB; OpenAPI
# and Core EvidenceController.MAX_BYTES). The pipeline takes exactly that much: the scan stream
# cap and the parser's input limit. An object above it is refused unread as failed(too_large).
# The pinned clamd.conf allows more (StreamMaxLength/MaxFileSize 201M) so clamd never truncates.
UPLOAD_MAX_BYTES = 209_715_200
SCAN_MAX_BYTES = UPLOAD_MAX_BYTES


@dataclass(frozen=True, slots=True)
class ParserLimits:
    """Parser limits: content limits (checked by the parser) and sandbox limits (OS-enforced)."""

    max_input_bytes: int = UPLOAD_MAX_BYTES
    archive_max_depth: int = 2  # a zip inside a zip; a third level is rejected
    archive_max_entries: int = 1_000
    archive_max_uncompressed: int = 100 * MIB  # a separate limit from the input size
    archive_max_ratio: int = 100
    json_max_depth: int = 32  # the DLP engine's structured depth limit
    xml_max_depth: int = 32
    xml_max_elements: int = 1_000_000
    csv_max_field: int = 1 * MIB
    csv_max_columns: int = 10_000
    # XML parts of OOXML packages (nested tables, drawings and text boxes go deeper than plain
    # XML evidence; a large sheet has many elements).
    ooxml_xml_max_depth: int = 128
    ooxml_xml_max_elements: int = 5_000_000
    # UTF-8 bytes of shared strings resolved into XLSX cells, per upload: a few long strings
    # referenced by millions of cells are an expansion bomb (archive_too_large).
    ooxml_max_resolved_bytes: int = 256 * MIB
    # Units in one parser document (pages, OOXML parts, archive entries, OCR results).
    max_units: int = 10_000
    # PDF (pypdf, inside the child). Decoded stream bytes are counted against a running budget;
    # one stream above pdf_max_stream_bytes is a decompression bomb (compression_ratio), the total
    # above pdf_max_decoded_bytes is archive_too_large.
    pdf_max_pages: int = 2_000
    pdf_max_objects: int = 500_000
    pdf_max_stream_bytes: int = 64 * MIB
    pdf_max_decoded_bytes: int = 512 * MIB
    pdf_max_depth: int = 32  # name trees, outlines, action chains, form-field trees, XObjects
    # Images exported for OCR (checked in the child and again, from the file headers, by the
    # parent before Tesseract runs).
    image_max_pixels: int = 40_000_000
    image_max_bytes: int = 50 * MIB
    ocr_max_images: int = 100
    ocr_max_total_pixels: int = 400_000_000
    ocr_max_total_bytes: int = 200 * MIB
    # Sandbox (subprocess) limits.
    cpu_seconds: int = 120
    # Measured 2026-12-08 (macOS, Python 3.13, peak RSS of the child): 200 MiB of ASCII text
    # ~0.8 GiB; 200 MiB of BMP UTF-8 text ~1.0 GiB; worst case, 200 MiB of ASCII plus one astral
    # character (4-byte str storage) ~1.55 GiB. 3 GiB leaves ~2x headroom for that case and for
    # address space beyond RSS under RLIMIT_AS (Linux). Structured inputs that expand further
    # (CSV with tiny fields, deep XML) hit the limit and are rejected (parse_resource_limit),
    # never passed. The 1.5c-2 parser task needs at least 4 GiB.
    memory_bytes: int = 3 * 1024 * MIB
    # PDF and OOXML children (pypdf object graphs and XML parts) get the 4 GiB noted above.
    document_memory_bytes: int = 4 * 1024 * MIB
    output_bytes: int = 4 * UPLOAD_MAX_BYTES  # capped further at 4x max_input_bytes (output_cap)
    open_files: int = 32
    wall_seconds: float = 600.0  # LLD section 8.1: parser tasks time out after 10 minutes

    @property
    def output_cap(self) -> int:
        """The child's output limit (RLIMIT_FSIZE and the parent's read limit)."""
        return min(self.output_bytes, 4 * self.max_input_bytes)

    def to_json(self) -> dict[str, int | float]:
        return asdict(self)

    @classmethod
    def from_json(cls, data: dict[str, object]) -> ParserLimits:
        known = {k: v for k, v in data.items() if k in cls.__dataclass_fields__}
        for key, value in known.items():
            if not isinstance(value, (int, float)) or isinstance(value, bool) or value <= 0:
                raise ValueError(f"invalid limit {key}")
        return cls(**known)  # type: ignore[arg-type]


# ---------- Reason codes ----------

# Scan stage.
MALWARE_DETECTED = "malware_detected"
SCAN_LIMIT_EXCEEDED = "scan_limit_exceeded"  # clamd Heuristics.Limits.Exceeded.*
ENCRYPTED_CONTENT = "encrypted_content"  # clamd Heuristics.Encrypted.*
SCAN_HEURISTIC = "scan_heuristic"  # other clamd Heuristics.* (broken media or executables...)
SCAN_ERROR = "scan_error"
TOO_LARGE = "too_large"

# Parse stage: types and sniffing.
UNSUPPORTED_TYPE = "unsupported_type"
TYPE_MISMATCH = "type_mismatch"
POLYGLOT = "polyglot"
BINARY_CONTENT = "binary_content"
# Parse stage: formats.
MALFORMED_CSV = "malformed_csv"
MALFORMED_JSON = "malformed_json"
MALFORMED_XML = "malformed_xml"
JSON_TOO_DEEP = "json_too_deep"
XML_TOO_DEEP = "xml_too_deep"
XML_TOO_MANY_ELEMENTS = "xml_too_many_elements"
XML_DOCTYPE = "xml_doctype"
# Parse stage: archives.
ARCHIVE_TOO_DEEP = "archive_too_deep"
TOO_MANY_ENTRIES = "too_many_entries"
ARCHIVE_TOO_LARGE = "archive_too_large"
COMPRESSION_RATIO = "compression_ratio"
UNSAFE_PATH = "unsafe_path"
ENCRYPTED_ARCHIVE = "encrypted_archive"
UNSUPPORTED_COMPRESSION = "unsupported_compression"
DUPLICATE_ENTRY = "duplicate_entry"
OVERLAPPING_ENTRIES = "overlapping_entries"
MALFORMED_ARCHIVE = "malformed_archive"
# Parse stage: documents (1.5c-2 local).
PDF_ENCRYPTED = "pdf_encrypted"
PDF_MALFORMED = "pdf_malformed"
PDF_TOO_MANY_PAGES = "pdf_too_many_pages"
OOXML_MALFORMED = "ooxml_malformed"
MACRO_CONTENT = "macro_content"
IMAGE_TOO_LARGE = "image_too_large"
OCR_FAILED = "ocr_failed"  # an OCR run failed, timed out or the per-document budget ran out
OCR_UNAVAILABLE = "ocr_unavailable"  # OCR is needed and no usable Tesseract is configured
# Parse stage: sandbox.
PARSE_TIMEOUT = "parse_timeout"
PARSE_RESOURCE_LIMIT = "parse_resource_limit"
PARSE_CRASHED = "parse_crashed"
PARSE_OUTPUT_INVALID = "parse_output_invalid"

# DLP stage (engine reasons are mapped to "dlp_<reason>").
DLP_LINE_TOO_LONG = "dlp_line_too_long"
DLP_INPUT_INVALID = "dlp_input_invalid"
IS_A_DRAFT = "is_a_draft"  # Core's word for it too (FR-EVP-05)

# Processing failures (reported with "failed", not as a content verdict).
OBJECT_MISSING = "object_missing"
OBJECT_CHANGED = "object_changed"  # the quarantine bytes differ from those scanned (TOCTOU)
OUTPUT_NAMES_TAKEN = "output_names_taken"  # no free name for the parser output (ADR-0010 amendment 10)
INTERNAL_ERROR = "internal_error"
OUT_OF_MEMORY = "out_of_memory"  # of the stage itself
DLP_OUT_OF_MEMORY = "dlp_out_of_memory"  # as the DLP engine reports it

# Set by whoever runs the child, not by the child.
SANDBOX_REASONS = frozenset(
    {PARSE_TIMEOUT, PARSE_RESOURCE_LIMIT, PARSE_CRASHED, PARSE_OUTPUT_INVALID, OCR_UNAVAILABLE}
)

# The only reasons a parser child may report; anything else is parse_output_invalid. The sandbox
# reasons above and ocr_unavailable are set by the parent only.
PARSE_REASONS = frozenset(
    {
        TOO_LARGE,
        UNSUPPORTED_TYPE,
        TYPE_MISMATCH,
        POLYGLOT,
        BINARY_CONTENT,
        MALFORMED_CSV,
        MALFORMED_JSON,
        MALFORMED_XML,
        JSON_TOO_DEEP,
        XML_TOO_DEEP,
        XML_TOO_MANY_ELEMENTS,
        XML_DOCTYPE,
        ARCHIVE_TOO_DEEP,
        TOO_MANY_ENTRIES,
        ARCHIVE_TOO_LARGE,
        COMPRESSION_RATIO,
        UNSAFE_PATH,
        ENCRYPTED_ARCHIVE,
        UNSUPPORTED_COMPRESSION,
        DUPLICATE_ENTRY,
        OVERLAPPING_ENTRIES,
        MALFORMED_ARCHIVE,
        PDF_ENCRYPTED,
        PDF_MALFORMED,
        PDF_TOO_MANY_PAGES,
        OOXML_MALFORMED,
        MACRO_CONTENT,
        IMAGE_TOO_LARGE,
        OCR_FAILED,
    }
)
