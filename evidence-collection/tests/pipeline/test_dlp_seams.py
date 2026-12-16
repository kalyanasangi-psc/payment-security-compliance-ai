"""Split values in the DLP stage (increment 1.5d): a PAN split across pages, across the text
chunk cut (which falls right after a "\\n") or across CSV cells is redacted before storage.

Synthetic data only: the test PAN 4111 1111 1111 1111 (Luhn-valid, never issued)."""

from __future__ import annotations

import json
from typing import Any

from conftest import SpyDlp

from psc_evidence.pipeline.stages import TEXT_CHUNK_CHARS, EngineDlp, _apply_dlp, _chunks

PAN = "4111111111111111"
MARKER = "[REDACTED:pan]"


def _clean(units: list[dict[str, Any]], document_format: str = "pdf") -> dict[str, Any]:
    verdict = _apply_dlp(EngineDlp(), {"format": document_format, "units": units})
    assert verdict.reason is None and verdict.document is not None
    assert "pan" in verdict.categories and verdict.redactions >= 2
    return verdict.document


def _no_pan(document: dict[str, Any]) -> bool:
    text = json.dumps(document)
    return all(PAN[i : i + 6] not in text for i in range(len(PAN) - 5))


def _text(name: str, content: str) -> dict[str, Any]:
    return {"name": name, "format": "text", "content": content}


def test_a_pan_split_across_page_1_and_page_2_is_redacted() -> None:
    document = _clean([_text("page-1", "Card on file 4111 1111"), _text("page-2", "1111 1111 expires 12/29")])
    assert _no_pan(document)
    assert [u["content"] for u in document["units"]] == [f"Card on file {MARKER}", f"{MARKER} expires 12/29"]


def test_pages_meet_even_with_annotation_units_between_them() -> None:
    document = _clean(
        [
            _text("report.pdf/page-1", "Card on file 4111 1111"),
            _text("report.pdf/page-1:annotations", "Text | Contents: reviewed by the assessor on site"),
            _text("report.pdf/ocr:page-2", "never matched: not a page body name"),
            _text("ocr:report.pdf/page-2", "1111 1111 expires 12/29"),
        ]
    )
    assert _no_pan(document)


def test_a_pan_split_at_the_chunk_cut_after_a_newline_is_redacted() -> None:
    filler = ("x" * 99 + "\n") * ((TEXT_CHUNK_CHARS - 200) // 100)
    line = "card 4111 1111\n"
    pad = "z" * (TEXT_CHUNK_CHARS - len(filler) - len(line) - 6) + "\n"
    head = filler + pad + line  # 5 characters short of the chunk size: the next line is cut off
    text = head + "1111 1111 end\n" + "y" * 200 + "\n"
    chunks = list(_chunks(text))
    assert len(chunks) == 2 and chunks[0] == head  # the cut falls right after "4111 1111\n"
    spy = SpyDlp()
    verdict = _apply_dlp(spy, {"format": "text", "units": [_text("", text)]})
    assert verdict.reason is None and verdict.document is not None
    content = verdict.document["units"][0]["content"]
    assert content.endswith(f"card {MARKER}{MARKER} end\n" + "y" * 200 + "\n")
    assert "pan" in verdict.categories
    assert spy.calls == 3  # two chunks and their seam


def test_a_pan_split_across_two_csv_cells_is_redacted() -> None:
    rows = [["id", "note", "amount"], ["1", "card 4111 1111", "1111 1111"]]
    verdict = _apply_dlp(
        EngineDlp(), {"format": "csv", "units": [{"name": "", "format": "csv", "content": rows}]}
    )
    assert verdict.document is not None
    assert verdict.document["units"][0]["content"] == [
        ["id", "note", "amount"],
        ["1", f"card {MARKER}", MARKER],
    ]


def test_a_rejecting_value_across_a_seam_rejects_the_upload() -> None:
    units = [_text("page-1", "-----BEGIN RSA"), _text("page-2", "PRIVATE KEY-----")]
    # "\n" between pages is not the PEM header's single space: not a key header across pages.
    assert _apply_dlp(EngineDlp(), {"format": "pdf", "units": units}).reason is None
    units = [{"name": "", "format": "csv", "content": [["a", "b"], ["-----BEGIN RSA", "PRIVATE KEY-----"]]}]
    verdict = _apply_dlp(EngineDlp(), {"format": "csv", "units": units})
    assert verdict.reason == "dlp_prohibited_content" and verdict.document is None


def test_clean_neighbours_stay_unchanged() -> None:
    units = [_text("page-1", "order 4111 1111"), _text("page-2", "1111 1112 shipped")]
    verdict = _apply_dlp(EngineDlp(), {"format": "pdf", "units": units})
    assert verdict.document is not None and verdict.redactions == 0
    assert verdict.document["units"] == units
