"""Release gate #28: the synthetic malicious-file corpus (RELEASE_GATES.md; ADR-0010).

100% of the corpus is stopped at the expected stage with the expected reason; nothing reaches
the DLP engine; Core never receives ``accepted``; no quarantine, intermediate or evidence object
remains. Runs against a real ClamAV (digest-pinned image), the real parser sandbox and, for the
OCR items, the real Tesseract. A report is written to build/malicious-gate-report.json.

The ``accepted`` items (1.5c-2) are the exception by design: active PDF content and OOXML external
relationships must come through only as text (never executed or fetched), and a synthetic PAN in
an annotation, hidden sheet, comment, hidden text or scanned image must be redacted. Exactly one
evidence object remains for them, and nothing else.

Tesseract items run wherever Tesseract 5 is installed. Where it is missing they are reported as
not run locally, and they FAIL when ``CI`` is set (the CI workflow installs Tesseract).
"""

from __future__ import annotations

import json
import os
import re
import time
from dataclasses import replace
from pathlib import Path

from conftest import Clamd, World, make_world
from malicious_corpus import Item, corpus

from psc_evidence.pipeline.ocr import OcrConfig, Tesseract
from psc_evidence.pipeline.ports import Stage
from psc_evidence.pipeline.stages import PipelineConfig, StageOutcome, parse, run_until_idle, scan, submit

REPORT = Path(__file__).resolve().parents[2] / "build" / "malicious-gate-report.json"


# Every reason the corpus must exercise (G4): a change to the corpus or the codes shows up here.
EXPECTED_REASONS = {
    "malware_detected",
    "encrypted_content",
    "scan_limit_exceeded",
    "scan_heuristic",
    "too_large",
    "compression_ratio",
    "archive_too_large",
    "archive_too_deep",
    "too_many_entries",
    "unsafe_path",
    "overlapping_entries",
    "duplicate_entry",
    "polyglot",
    "type_mismatch",
    "unsupported_type",
    "xml_doctype",
    "json_too_deep",
    "malformed_csv",
    "malformed_json",
    "binary_content",
    "parse_timeout",
    "parse_crashed",
    "parse_resource_limit",
    "parse_output_invalid",
    "object_changed",
    # 1.5c-2: PDF, OOXML, images and OCR.
    "pdf_malformed",
    "pdf_encrypted",
    "pdf_too_many_pages",
    "macro_content",
    "image_too_large",
    "ocr_failed",
    "ocr_unavailable",
}


# A run of 13-19 digits, optionally separated by single spaces or hyphens: nothing that could
# be a PAN (or a fragment of one long enough to matter) may remain in accepted evidence (L7).
_DIGIT_RUN = re.compile(r"(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)")


def _tesseract_available() -> bool:
    return Tesseract(OcrConfig()).version() is not None


def _check(item: Item, tmp: Path, clamd: Clamd) -> dict[str, object]:
    config = PipelineConfig(backoff_seconds=0.0)
    if item.limits is not None:
        config = replace(config, parser_limits=item.limits)
    if item.parser_command is not None:
        config = replace(config, parser_command=item.parser_command)
    if item.ocr is not None:
        config = replace(config, ocr=item.ocr)
    world = make_world(tmp, clamd.scanner, config)
    data = item.build()
    started = time.monotonic()
    upload_id, key = world.upload(data, item.content_type)
    if item.sparse_size is not None:
        world.inflate(key, item.sparse_size)
        assert world.quarantine.head(key).size == item.sparse_size
    submit(world.pipeline, upload_id, key)
    if item.swap_intermediate is not None:
        scanned = world.queue.receive(Stage.SCAN)
        assert scanned is not None
        first = [scan(world.pipeline, scanned)]
        parse_message = world.queue.receive(Stage.PARSE)
        assert parse_message is not None
        first.append(parse(world.pipeline, parse_message))
        dlp_message = world.queue.receive(Stage.DLP)
        assert dlp_message is not None and dlp_message.intermediate_key is not None
        world.intermediate.put(dlp_message.intermediate_key, item.swap_intermediate(), "application/json")
        world.queue.send(Stage.DLP, dlp_message)
        outcomes = [*first, *run_until_idle(world.pipeline)]
    elif item.swap_after_scan is not None:
        message = world.queue.receive(Stage.SCAN)
        assert message is not None
        first = scan(world.pipeline, message)
        world.quarantine.put(key, item.swap_after_scan(), item.content_type)
        outcomes = [first, *run_until_idle(world.pipeline)]
    else:
        outcomes = run_until_idle(world.pipeline)
    elapsed = round(time.monotonic() - started, 2)
    record = world.core.uploads[upload_id]
    final = outcomes[-1]
    if item.status == "accepted":
        problems = _accepted_problems(item, world, record, final)
        return _record(item, final, data, elapsed, problems)
    problems = []
    if (final.status, final.stage.value, final.reason) != (item.status, item.stage, item.reason):
        problems.append(f"outcome {final.status}/{final.stage.value}/{final.reason}")
    if item.status == "rejected":
        core = (record.stage, record.rejection_stage, record.rejection_reason)
        expected: tuple[object, ...] = ("rejected", item.stage, item.reason)
    else:
        core, expected = (record.stage, record.failure_reason), ("failed", item.reason)
    if core != expected:
        problems.append(f"core {core}")
    if world.dlp.calls:
        problems.append(f"dlp called {world.dlp.calls}x")
    if world.core.accepted_uploads():
        problems.append("core accepted called")
    if world.leftovers():
        problems.append(f"leftover files {world.leftovers()[:5]}")
    if world.queue.dead_letters:
        problems.append(f"dead letters {world.queue.dead_letters}")
    return _record(item, final, data, elapsed, problems)


def _accepted_problems(item: Item, world: World, record: object, final: StageOutcome) -> list[str]:
    """Accepted only in neutralised form: one evidence object, the expected text present, the
    PAN absent and redacted, the expected transformations; nothing else left behind."""
    problems = []
    if (final.status, final.stage.value) != ("accepted", "dlp"):
        problems.append(f"outcome {final.status}/{final.stage.value}/{final.reason}")
        return problems
    cleaned = getattr(record, "cleaned", None)
    keys = world.evidence.keys()
    if cleaned is None or keys != [cleaned.object_key]:
        return [*problems, f"evidence objects {keys}"]
    content = world.evidence.get(cleaned.object_key, 50_000_000).decode("utf-8")
    problems += [f"missing {text!r}" for text in item.present if text not in content]
    problems += ["synthetic PAN not redacted" for text in item.absent if text in content]
    if _DIGIT_RUN.search(content):
        problems.append("a 13-19 digit run remains")
    if not set(item.categories) <= set(cleaned.categories):
        problems.append(f"categories {cleaned.categories}")
    steps = tuple(t.step for t in cleaned.transformations)
    if steps != item.transformations:
        problems.append(f"transformations {steps}")
    if world.quarantine.keys() or world.intermediate.keys():
        problems.append("quarantine or intermediate objects left")
    work = [w for w in world.leftovers() if w.startswith("work:")]
    if work:
        problems.append(f"leftover work files {work[:5]}")
    if world.queue.dead_letters:
        problems.append(f"dead letters {world.queue.dead_letters}")
    return problems


def _record(
    item: Item, final: StageOutcome, data: bytes, elapsed: float, problems: list[str]
) -> dict[str, object]:
    return {
        "item": item.name,
        "expectedStage": item.stage,
        "expectedStatus": item.status,
        "expectedReason": item.reason,
        "stage": final.stage.value,
        "status": final.status,
        "reason": final.reason,
        "bytes": item.sparse_size or len(data),
        "seconds": elapsed,
        "passed": not problems,
        "problems": problems,
    }


def test_malicious_corpus_is_fully_rejected(tmp_path: Path, clamd: Clamd) -> None:
    items = corpus()
    tesseract = _tesseract_available()
    in_ci = bool(os.environ.get("CI"))
    results = []
    not_run = []
    for item in items:
        if item.requires_tesseract and not tesseract:
            if in_ci:
                results.append({"item": item.name, "passed": False, "problems": ["tesseract missing in CI"]})
            else:
                not_run.append(item.name)
            continue
        results.append(_check(item, tmp_path / item.name, clamd))
    failed = [r for r in results if not r["passed"]]
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    REPORT.write_text(
        json.dumps(
            {
                "gate": 28,
                "scanner": clamd.scanner.version(),
                "clamavStartupSeconds": clamd.startup_seconds,
                "tesseract": Tesseract(OcrConfig()).version(),
                "items": len(results),
                "stoppedAsExpected": len(results) - len(failed),
                "rate": round((len(results) - len(failed)) / len(results), 4),
                "acceptedNeutralised": sorted(item.name for item in items if item.status == "accepted"),
                "notRun": not_run,
                "reasons": sorted({item.reason for item in items if item.reason}),
                "results": results,
            },
            indent=2,
            allow_nan=False,
        )
        + "\n"
    )
    assert not failed, json.dumps(failed, indent=2)
    assert {item.reason for item in items if item.status != "accepted"} == EXPECTED_REASONS
    assert len({item.name for item in items}) == len(items)
