"""Release gate #2 / FR-ING-04: the seeded DLP corpus (TEST_STRATEGY §4, ADR-0010 amendment 1).

Every seeded prohibited item is blocked or redacted, under its own category, and no seeded value
survives in the output. False positives on the clean corpus stay at or below 1% of documents.
A per-category report is written to build/dlp-corpus-report.json.

Increment 1.5d (engine 1.1.0): with the seam pass on, every seeded text PAN split in two (pages,
chunks or message parts) is still redacted, and the clean corpus is re-measured with seams
between neighbouring documents and at every space and the midpoint of each document.
"""

from __future__ import annotations

import json
import re
from collections import Counter
from pathlib import Path

from corpus import Doc, negatives, positives

from psc_dlp import ENGINE_VERSION, DlpResult, load, scan_seams, scan_structured, scan_text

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


_ESCAPE = re.compile(r"%(?:25)*[0-9A-Fa-f]?$")


def _middle_cut(form: str) -> int | None:
    """A cut after a digit near the middle of ``form``, never inside a (nested) URL escape or an
    HTML character reference: a page or part break does not fall inside one character. None if
    every digit is inside one (such a value is only split contiguously, as at a chunk cut)."""

    def ok(k: int) -> bool:
        head = form[:k]
        in_escape = _ESCAPE.search(head) is not None
        in_reference = head.rfind("&") > head.rfind(";")
        return head[-1:].isdecimal() and not in_escape and not in_reference

    middle = len(form) // 2
    for distance in range(len(form)):
        for k in (middle - distance, middle + distance):
            if 0 < k < len(form) and ok(k):
                return k
    return None


def _split_survives(doc: Doc, separator: str) -> bool | None:
    """The PAN's display form cut in two parts, each scanned alone, then the seam pass with
    ``separator``: whether a seeded value survives (None: not exercised). A contiguous split
    ("", a chunk cut) is made at the exact middle; a part break ("\\n") after a digit near it."""
    assert doc.text is not None
    form = doc.secrets[-1]
    at = doc.text.find(form)
    offset = len(form) // 2 if separator == "" else _middle_cut(form)
    if at < 0 or len(form) < 2 or offset is None:
        return None
    cut = at + offset
    parts = []
    for part in (doc.text[:cut], doc.text[cut:]):
        result = scan_text(part)
        if result.outcome == "rejected":
            return False
        parts.append(str(result.content))
    seams = scan_seams(parts, separator=separator)
    if seams.outcome == "rejected":
        return False
    joined = separator.join(seams.content)  # type: ignore[arg-type]
    return any(_leaks(joined, secret) for secret in doc.secrets)


def _flagged_with_seams(clean: list[str]) -> set[int]:
    """Clean documents flagged by the per-document scan or by any seam they take part in."""
    flagged = {i for i, text in enumerate(clean) if scan_text(text).outcome != "clean"}
    neighbours = scan_seams(clean)
    if neighbours.outcome == "rejected":
        return set(range(len(clean)))
    flagged |= {int(f.path[1:-1]) for f in neighbours.findings}
    for i, text in enumerate(clean):
        cuts = sorted({k for k, ch in enumerate(text) if ch == " "} | {len(text) // 2})
        if any(scan_seams([text[:k], text[k:]]).outcome != "clean" for k in cuts):
            flagged.add(i)
    return flagged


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
    split = [doc for doc in positives() if doc.category == "pan" and doc.text is not None]
    split_results = [(doc, sep, _split_survives(doc, sep)) for doc in split for sep in ("\n", "")]
    split_missed = [f"{doc.kind}/{sep!r}" for doc, sep, survives in split_results if survives]
    split_total = sum(1 for _, _, survives in split_results if survives is not None)
    seam_flagged = len(_flagged_with_seams(clean))
    seam_rate = seam_flagged / len(clean)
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
                "engineVersion": ENGINE_VERSION,
                "seamSplitPans": split_total,
                "seamSplitMissed": len(split_missed),
                "falsePositiveDocumentsWithSeams": seam_flagged,
                "falsePositiveRateWithSeams": round(seam_rate, 4),
            },
            indent=2,
        )
        + "\n"
    )
    assert not missed, f"seeded items not blocked or redacted: {Counter(missed)}"
    assert not wrong_category, f"caught under another category: {wrong_category[:10]}"
    assert len(total) == 13, f"every category is seeded: {sorted(total)}"
    assert rate <= MAX_FALSE_POSITIVE_RATE, f"false-positive rate {rate:.2%}: {dict(false_positives)}"
    assert split_total >= 100, f"too few split PANs exercised: {split_total}"
    assert not split_missed, f"split PANs not redacted by the seam pass: {Counter(split_missed)}"
    assert seam_rate <= MAX_FALSE_POSITIVE_RATE, f"false-positive rate with seams {seam_rate:.2%}"
