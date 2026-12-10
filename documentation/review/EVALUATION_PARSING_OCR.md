# Evaluation — PDF, Office and OCR parsing for the evidence pipeline

| Item | Value |
|---|---|
| Date | 2026-12-10 |
| Required by | ADR-0010 (Docling "proposed; adoption needs an evaluation record"), HLD-O11 |
| Decision | Minimal stack (product owner, 2026-12-10); recorded in ADR-0010 amendment 4 |
| Scope | Text and structure extraction for DLP and downstream use; not layout fidelity |

## Candidates

| Criterion | Minimal stack: pypdf + own OOXML + Tesseract | Docling |
|---|---|---|
| Licence | pypdf BSD-3-Clause; OOXML code is first-party (standard library only); Tesseract and `eng` traineddata Apache-2.0 | MIT for the library; model weights and their transitive packages carry their own licences, each needing review |
| Dependencies | One pure-Python package (pypdf 7.3.1, no transitive packages on Python 3.13); one system binary (Tesseract) | PyTorch and ML models plus many transitive packages; a much larger image and SBOM |
| Fit with the parser sandbox | Runs inside the existing child unchanged (`python -I`, rlimits, audit hook blocking subprocess, sockets and ctypes). pypdf's optional `jbig2dec` subprocess is switched off. Tesseract runs as its own limited process from the parent | Native extensions, model loading and possible downloads would need the audit hook and network limits loosened, or a separate sandbox design |
| Attack surface on untrusted input | pypdf (pure Python, every decoded stream counted against a budget); our OOXML code reuses the zip and XML checks already in gate #28; Tesseract and Leptonica image decoders in a separate limited process, fed only header-checked bytes | PDF backends with native code, image libraries and ML runtime in one process |
| Resource bounds | Page, object, depth and decode budgets; per-image pixel and byte limits; per-document OCR time budget | Model inference memory and CPU; hard to bound per document |
| Extraction quality | Text layers, annotations, form fields, outlines, embedded files; DOCX including hidden, deleted and field text; every XLSX sheet including hidden ones, formulas and comments; PPTX slides, notes and comments; OCR of scanned pages and images. No reading-order or table-layout reconstruction | Better layout, table structure and reading order |
| What it does not read | Listed in a `coverage:unread` unit rather than dropped: EMF, WMF and GIF media, altChunk content, images on PDF pages that already have text, inline and appearance images (SVG is read as XML text); JBIG2, JPX, CCITT and CMYK page images (refused, `ocr_failed`); legacy binary Office files and macro-enabled files (refused) | Comparable gaps for vector and legacy formats |
| Measured | Gate #28: 84 items, all stopped or neutralised; synthetic PAN placements (SVG text as well as PDF annotation, hidden sheet, DOCX comment, hidden text, scanned image) all redacted | Not measured: not installed, because of the dependency and licence review it would need |

## Decision

The minimal stack meets the pipeline's purpose: getting all text in front of DLP before anything is stored or sent to a model, with bounded resources and no loosening of the sandbox. Layout quality matters for later retrieval work (Phase 2), not for DLP. Docling can be evaluated again for retrieval, in a separate sandbox, once that need is concrete.

## Residuals

- The unread media listed above are a DLP coverage gap. Unread content is not part of the parsed output passed to Core or the AI service, but anything it holds is not checked by DLP either. Rendering vector media and OCR of images on text pages are candidates for a later increment.
- CI runs Tesseract 5.3.4 (Ubuntu 24.04 package) while local development uses 5.5.5; recognition of the synthetic PAN image is gated in both.
