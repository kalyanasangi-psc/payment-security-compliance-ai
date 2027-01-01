"""A draft that was prepared on the platform never becomes evidence, in whatever form it comes back
(FR-EVP-05). Synthetic data only."""

from __future__ import annotations

import hashlib
import json
import time
from pathlib import Path

import pytest
from conftest import World
from synthetic_docs import docx, paragraph, text_pdf

from psc_evidence.pipeline.drafts import LABEL, is_labelled
from psc_evidence.pipeline.ports import RejectionStage, Stage

DRAFT = f"{LABEL}\n\n# Key policy\n\nKind: policy\n\nKeys are changed once a year.\n\n{LABEL}\n"
REPOSITORY = Path(__file__).parents[3]


def _document(content: object, kind: str = "text") -> dict[str, object]:
    return {"format": kind, "units": [{"name": "", "format": kind, "content": content}]}


def test_the_label_is_the_one_core_writes() -> None:
    source = REPOSITORY / "backend/src/main/java/com/psc/core/evidence/internal/DraftFile.java"
    assert f'LABEL = "{LABEL}"'.replace("\u2014", "\\u2014") in source.read_text()


@pytest.mark.parametrize(
    ("data", "content_type"),
    [
        pytest.param((DRAFT + "\n").encode(), "text/plain", id="a line more"),
        pytest.param(DRAFT.replace("\n", "\r\n").encode(), "text/plain", id="other line ends"),
        pytest.param(b"\xef\xbb\xbf" + DRAFT.encode(), "text/plain", id="byte order mark"),
        pytest.param(
            docx("".join(paragraph(line) for line in DRAFT.splitlines())),
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            id="docx",
        ),
        # The font of the synthetic PDF has no long dash; a PDF printer may write a short one too.
        pytest.param(
            text_pdf("Draft - not evidence. Keys are changed once a year."), "application/pdf", id="pdf"
        ),
        pytest.param(json.dumps({"a": [{"b": DRAFT}]}).encode(), "application/json", id="json"),
        pytest.param(f"<doc><t>{DRAFT}</t></doc>".encode(), "application/xml", id="xml"),
    ],
)
def test_a_changed_draft_is_rejected(world: World, data: bytes, content_type: str) -> None:
    outcomes = world.run(data, content_type)
    assert [(o.stage, o.status, o.reason) for o in outcomes][-1] == (Stage.DLP, "rejected", "is_a_draft")
    [record] = world.core.uploads.values()
    assert (record.stage, record.rejection_stage, record.rejection_reason) == (
        "rejected",
        RejectionStage.DLP,
        "is_a_draft",
    )
    assert world.leftovers() == []


def test_a_file_that_core_knows_as_a_draft_leaves_nothing_behind(world: World) -> None:
    data = b"A text without the label\n"
    world.core.drafts.add(hashlib.sha256(data).hexdigest())
    outcomes = world.run(data, "text/plain")
    assert [(o.stage, o.status, o.reason) for o in outcomes] == [(Stage.SCAN, "rejected", "is_a_draft")]
    assert world.leftovers() == []


def test_prohibited_data_stays_the_reason(world: World) -> None:
    track = ";" + "4111111111111111" + "=2812101123456789?"
    outcome = world.run(f"{DRAFT}{track}\n".encode(), "text/plain")[-1]
    assert outcome.reason is not None and outcome.reason.startswith("dlp_")


def test_an_ordinary_document_about_drafts_is_accepted(world: World) -> None:
    text = b"This policy replaces the draft. Notes are not evidence - see the approved list.\n"
    assert world.run(text, "text/plain")[-1].status == "accepted"


@pytest.mark.parametrize(
    "text",
    [
        "DRAFT \u2013 NOT EVIDENCE",
        "draft -- not\u00a0evidence",
        "**Draft** \u2014 *not* evidence",
        "Draft \u2014\nnot  evidence",
        "D" + "raft\u200b\u2014not\u2060evidence",
        "_Draft \u2212 not evidence_",
    ],
)
def test_spacing_dashes_and_case_do_not_matter(text: str) -> None:
    assert is_labelled(_document(f"x {text} y"))
    assert is_labelled(_document([["a", text]], "csv"))


def test_a_label_spread_over_neighbouring_texts_is_found() -> None:
    assert is_labelled(_document([["Draft \u2014", "not evidence"], ["Keys", "yearly"]], "csv"))
    assert is_labelled(_document([["Draft"], ["\u2014"], ["not evidence"]], "csv"))
    assert is_labelled(_document({"Draft \u2014": "not evidence"}, "json"))
    assert is_labelled(_document({"first": "Draft \u2014", "second": "not evidence"}, "json"))
    pages = [
        {"name": f"page {i}", "format": "text", "content": c}
        for i, c in enumerate(["Draft -", "not evidence"])
    ]
    assert is_labelled({"format": "pdf", "units": pages})
    assert not is_labelled(_document([["not evidence", "Draft \u2014"]], "csv"))


@pytest.mark.parametrize(
    "text",
    [
        "Draft not evidence",
        "overdraft - not evidence",
        "draft - not evidenced",
        "Draft policy - not evidence",
    ],
)
def test_other_words_are_no_label(text: str) -> None:
    assert not is_labelled(_document(text))


def test_hostile_text_takes_no_time() -> None:
    started = time.monotonic()
    for part in ("draft - ", "draft" + " " * 50, "draft " + "- " * 500, "Draft \u2014 not "):
        assert not is_labelled(_document(part * (2_000_000 // len(part))))
    assert not is_labelled(_document("draft" + " " * 2_000_000))
    assert not is_labelled(_document("draft" + " -" * 1_000_000))
    assert time.monotonic() - started < 5
