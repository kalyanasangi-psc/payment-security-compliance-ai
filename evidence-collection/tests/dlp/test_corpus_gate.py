"""Release gate #2 / FR-ING-04: the seeded DLP corpus (TEST_STRATEGY §4, ADR-0010 amendment 1).

Every seeded prohibited item is blocked or redacted, under its own category, and no seeded value
survives in the output. False positives on the clean corpus stay at or below 1% of documents.
A per-category report is written to build/dlp-corpus-report.json.
"""

from __future__ import annotations

import json
from collections import Counter
from pathlib import Path

from corpus import Doc, negatives, positives

from psc_evidence.dlp import DlpResult, load, scan_structured, scan_text

MAX_FALSE_POSITIVE_RATE = 0.01
REPORT = Path(__file__).resolve().parents[2] / "build" / "dlp-corpus-report.json"


def _scan(doc: Doc) -> DlpResult:
    return scan_text(doc.text) if doc.text is not None else scan_structured(doc.structured)


def _leaks(content: str, secret: str) -> bool:
    """The whole secret, or for longer secrets any 6 consecutive characters of it, survives."""
    if len(secret) < 8:
        return secret in content
    return any(secret[i : i + 6] in content for i in range(len(secret) - 5))


def _survives(result: DlpResult, secrets: tuple[str, ...]) -> bool:
    if result.outcome == "rejected":
        return result.content is not None
    content = (
        result.content if isinstance(result.content, str) else json.dumps(result.content, ensure_ascii=False)
    )
    return any(_leaks(content, secret) for secret in secrets)


def test_seeded_corpus_is_fully_blocked_or_redacted() -> None:
    ruleset = load()
    total: Counter[str] = Counter()
    missed: list[str] = []
    wrong_category: list[str] = []
    for doc in positives():
        total[doc.category] += 1
        result = _scan(doc)
        assert result.ruleset_version == ruleset.version
        assert result.ruleset_digest == ruleset.digest
        if result.outcome == "clean" or _survives(result, doc.secrets):
            missed.append(f"{doc.category}/{doc.kind}")
        elif doc.category not in result.categories:
            wrong_category.append(f"{doc.category}/{doc.kind} -> {result.categories}")
    clean = negatives()
    false_positives = Counter(category for text in clean for category in scan_text(text).categories)
    flagged = sum(1 for text in clean if scan_text(text).outcome != "clean")
    rate = flagged / len(clean)
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    REPORT.write_text(
        json.dumps(
            {
                "rulesetVersion": ruleset.version,
                "rulesetDigest": ruleset.digest,
                "seeded": dict(sorted(total.items())),
                "seededTotal": sum(total.values()),
                "missed": len(missed),
                "wrongCategory": len(wrong_category),
                "cleanDocuments": len(clean),
                "falsePositiveDocuments": flagged,
                "falsePositiveRate": round(rate, 4),
                "falsePositiveCategories": dict(false_positives),
            },
            indent=2,
        )
        + "\n"
    )
    assert not missed, f"seeded items not blocked or redacted: {Counter(missed)}"
    assert not wrong_category, f"caught under another category: {wrong_category[:10]}"
    assert len(total) == 13, f"every category is seeded: {sorted(total)}"
    assert rate <= MAX_FALSE_POSITIVE_RATE, f"false-positive rate {rate:.2%}: {dict(false_positives)}"
