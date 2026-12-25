"""The in-memory Core answers every stage report as the real one does: both run intake_cases.json
(Core: PipelineRepeatsTest). The pipeline tests rely on this."""

from __future__ import annotations

import dataclasses
import json
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from uuid import uuid4

import pytest

from psc_evidence.pipeline.local import InMemoryCoreIntake, UploadRecord
from psc_evidence.pipeline.ports import (
    Cleaned,
    DlpOutcome,
    IntakeRefusedError,
    IntakeResult,
    RejectionStage,
    Transformation,
    Verdict,
)

CASES: dict[str, dict[str, str]] = json.loads(
    (Path(__file__).parent / "intake_cases.json").read_text(encoding="utf-8")
)["answers"]
ORIGINAL, OUTPUT, OTHER = "a" * 64, "b" * 64, "c" * 64
AT = datetime(2026, 12, 7, 10, tzinfo=UTC)
LATER = datetime(2026, 12, 7, 11, tzinfo=UTC)


def _reports(core: InMemoryCoreIntake, u: UploadRecord) -> dict[str, Callable[[], IntakeResult]]:
    scanner, parser, dlp = (core.as_identity(i) for i in ("scanner", "parser", "dlp"))
    prefix, up = f"{u.tenant_id}/{u.upload_id}/", u.upload_id
    good = Cleaned(
        object_key=prefix + "cleaned",
        integrity_sha256="d" * 64,
        classification="confidential",
        dlp_outcome=DlpOutcome.CLEAN,
        ruleset_version="rules-1",
        redaction_count=0,
        categories=(),
        transformations=(Transformation("parse", "parser", "1.0.0", AT),),
        original_sha256=ORIGINAL,
        input_sha256=OUTPUT,
    )
    later = (Transformation("parse", "parser", "1.0.0", LATER),)
    key = prefix + "again"
    malware, clean = Verdict.REJECTED, Verdict.CLEAN

    def accept(**changes: object) -> Callable[[], IntakeResult]:
        return lambda: dlp.accepted(up, dataclasses.replace(good, **changes))  # type: ignore[arg-type]

    return {
        "received": lambda: scanner.received(up, ORIGINAL, 10),
        "received_other_hash": lambda: scanner.received(up, OTHER, 10),
        "received_other_size": lambda: scanner.received(up, ORIGINAL, 9),
        "scanned_clean": lambda: scanner.scanned(up, "scanner-1", clean, None),
        "scanned_clean_newer_scanner": lambda: scanner.scanned(up, "scanner-2", clean, None),
        "scanned_malware": lambda: scanner.scanned(up, "scanner-1", malware, "malware_detected"),
        "scanned_malware_newer_scanner": lambda: scanner.scanned(
            up, "scanner-2", malware, "malware_detected"
        ),
        "parsed": lambda: parser.parsed(up, "parser-1", OUTPUT, ORIGINAL),
        "parsed_other_output": lambda: parser.parsed(up, "parser-1", OTHER, ORIGINAL),
        "parsed_other_original": lambda: parser.parsed(up, "parser-1", OUTPUT, OTHER),
        "rejected_parse": lambda: parser.rejected(up, RejectionStage.PARSE, "too_deep", ORIGINAL),
        "rejected_parse_other_original": lambda: parser.rejected(up, RejectionStage.PARSE, "too_deep", OTHER),
        "rejected_dlp": lambda: dlp.rejected(up, RejectionStage.DLP, "prohibited", ORIGINAL),
        "accepted": accept(),
        "accepted_other_time": accept(transformations=later),
        "accepted_other_key": accept(object_key=key),
        "accepted_other_key_and_time": accept(object_key=key, transformations=later),
        "accepted_other_key_and_content": accept(object_key=key, integrity_sha256=OTHER),
        "accepted_other_key_and_input": accept(object_key=key, input_sha256=OTHER),
        "failed_scan": lambda: scanner.failed(up, "timeout"),
        "failed_scan_other_reason": lambda: scanner.failed(up, "internal_error"),
        "failed_scan_handover": lambda: scanner.failed(up, "timeout", handover=True),
        "failed_parse": lambda: parser.failed(up, "timeout"),
        "failed_parse_handover": lambda: parser.failed(up, "timeout", handover=True),
        "failed_dlp": lambda: dlp.failed(up, "timeout"),
        "failed_dlp_handover": lambda: dlp.failed(up, "timeout", handover=True),
    }


# The reports that bring an upload to each stage.
PATHS = {
    "created": (),
    "received": ("received",),
    "scanned": ("received", "scanned_clean"),
    "parsed": ("received", "scanned_clean", "parsed"),
    "accepted": ("received", "scanned_clean", "parsed", "accepted"),
    "rejected_scan": ("received", "scanned_malware"),
    "rejected_parse": ("received", "scanned_clean", "rejected_parse"),
    "rejected_dlp": ("received", "scanned_clean", "parsed", "rejected_dlp"),
    "failed": ("failed_scan",),
}


@pytest.mark.parametrize("stage", PATHS)
@pytest.mark.parametrize("report", CASES)
def test_answer(report: str, stage: str) -> None:
    core = InMemoryCoreIntake("rules-1")
    record = core.register(uuid4(), "text/csv", 10)
    reports = _reports(core, record)
    for step in PATHS[stage]:
        assert reports[step]().changed
    before = dataclasses.replace(record)
    try:
        result = reports[report]()
        answer = "changed" if result.changed else "repeat"
        assert result.stage == record.stage
    except IntakeRefusedError as e:
        answer = e.code
    assert answer == CASES[report][stage]
    assert (record == before) == (answer != "changed")


def test_every_report_has_cases_for_every_stage() -> None:
    core = InMemoryCoreIntake("rules-1")
    assert set(CASES) == set(_reports(core, core.register(uuid4(), "text/csv", 10)))
    assert all(set(answers) == set(PATHS) for answers in CASES.values())
