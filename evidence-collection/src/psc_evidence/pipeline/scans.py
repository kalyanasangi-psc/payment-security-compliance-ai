"""Reports of security scanners: SARIF 2.1 (Semgrep and others), Trivy JSON and CycloneDX JSON (FR-COL-05),
and the results of our own security tests (FR-TEST-10).

:func:`reduce` runs in the parser's child process. It keeps what a finding is, how severe it is and where
it was found, and drops the rest: code excerpts, messages (they can quote code or a found secret), code
flows and fixes. :func:`reports` reads the same from the cleaned document, after DLP, for Core. After
DLP no value is changed any more: what does not fit is left out.

A finding never says that a requirement is met or not met, and a report without findings does not say
that there are none: it names the tool, what it looked at and when, or that it does not say so.
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Iterator
from datetime import UTC, datetime
from typing import Any

KEY = "scanReports"
OWN_FORMAT = "psc-security-test-1"  # security-testing/src/psc_testing/service.py
FORMATS = ("sarif", "trivy", "cyclonedx", "security_test")
SEVERITIES = ("critical", "high", "medium", "low", "info", "unknown")
MAX_REPORTS = 20
MAX_FINDINGS = 500  # kept of a report, the most severe first
MAX_FINDINGS_TOTAL = 1000  # of a file
MAX_BYTES = 800_000  # of the findings of a file: Core takes at most 1 MiB with one call
MAX_PARTS = 5000
_LEVELS = {"error": "high", "warning": "medium", "note": "low", "none": "info"}
_UNPRINTABLE = re.compile(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2060-\u206f\ufeff]")
_LIMITS = {
    "rule": 200,
    "title": 300,
    "component": 300,
    "componentVersion": 100,
    "fixedVersion": 200,
    "place": 500,
}
_NOT_UNDERSTOOD = object()


def _units(text: str) -> int:
    """Its length as Core counts it (UTF-16)."""
    return len(text) + sum(c > "\uffff" for c in text)


def _text(value: object, limit: int) -> str | None:
    """Before DLP. The cut never leaves a part of a card number that DLP would not recognise."""
    from psc_evidence.pipeline.parser import TRUNCATED, truncate  # noqa: PLC0415 - it imports this module

    if not isinstance(value, str):
        return None
    text = _UNPRINTABLE.sub(" ", value).strip()
    if _units(text) > limit:
        room = limit - len(TRUNCATED) - 1
        head = text[:room]
        text = truncate(text, room - (_units(head) - len(head)))
    return text or None


def _checked(value: object, limit: int) -> str | None:
    """After DLP: the value as it is, or nothing."""
    if not isinstance(value, str) or _UNPRINTABLE.search(value) or value != value.strip():
        return None
    return value if value and _units(value) <= limit else None


def _map(value: object) -> dict[str, Any]:
    return value if isinstance(value, dict) else {}


def _list(value: object) -> list[Any]:
    return value if isinstance(value, list) else []


def _count(value: object) -> int | None:
    return value if isinstance(value, int) and not isinstance(value, bool) and 0 <= value < 2**31 else None


def _line(value: object) -> int | None:
    return _count(value) or None


def _severity(value: object) -> str:
    name = value.strip().lower() if isinstance(value, str) else ""
    if name in ("informational", "none", "negligible"):
        return "info"
    if name == "moderate":
        return "medium"
    return name if name in SEVERITIES else "unknown"


def _time(value: object) -> str | None:
    """The time in UTC; None if it is missing, unreadable, without a zone or not yet over."""
    if not isinstance(value, str) or len(value) > 40:
        return None
    # Some tools write nanoseconds.
    text = re.sub(r"(\.\d{6})\d+", r"\1", value.strip())
    try:
        at = datetime.fromisoformat(text)
        if at.tzinfo is None:
            return None
        at = at.astimezone(UTC)
    except (ValueError, OverflowError):
        return None
    if not datetime(2000, 1, 1, tzinfo=UTC) <= at <= datetime.now(UTC):
        return None
    return at.replace(microsecond=0).isoformat().replace("+00:00", "Z")


def _finding(rule: object, severity: str, **parts: object) -> object:
    """A finding, or _NOT_UNDERSTOOD if it does not even have a name."""
    name = _text(rule, _LIMITS["rule"])
    if name is None:
        return _NOT_UNDERSTOOD
    found: dict[str, Any] = {"rule": name, "severity": severity, "line": _line(parts.pop("line", None))}
    found.update({key: _text(value, _LIMITS[key]) for key, value in parts.items()})
    return found


def _report(
    kind: str,
    tool: object,
    version: object,
    target: object,
    at: object,
    found: Iterator[object],
    completed: bool | None = None,
) -> dict[str, Any]:
    kept: list[dict[str, Any]] = []
    unclear = 0
    for item in found:
        if isinstance(item, dict):
            kept.append(item)
        else:
            unclear += 1
    total = len(kept)
    kept.sort(key=lambda f: SEVERITIES.index(f["severity"]))
    return {
        "format": kind,
        "tool": _text(tool, 200),
        "toolVersion": _text(version, 200),
        "target": _text(target, 500),
        "scannedAt": _time(at),
        "completed": completed,
        "findings": total,
        "notUnderstood": unclear,
        "items": kept[:MAX_FINDINGS],
    }


# ---------- SARIF ----------


def _sarif(document: dict[str, Any]) -> list[dict[str, Any]]:
    reports = []
    for entry in _list(document.get("runs"))[: MAX_REPORTS + 1]:  # one too many: the file is rejected
        run = _map(entry)
        tool = _map(run.get("tool"))
        driver = _map(tool.get("driver"))
        rules: dict[str, dict[str, Any]] = {}
        for part in [driver, *map(_map, _list(tool.get("extensions")))]:
            for rule in map(_map, _list(part.get("rules"))):
                if isinstance(rule.get("id"), str):
                    rules.setdefault(rule["id"], rule)
        ended = [_map(i).get("executionSuccessful") for i in _list(run.get("invocations"))]
        times = [_map(i).get("endTimeUtc") for i in _list(run.get("invocations"))]
        sources = [_map(s).get("repositoryUri") for s in _list(run.get("versionControlProvenance"))]
        reports.append(
            _report(
                "sarif",
                driver.get("name"),
                driver.get("semanticVersion") or driver.get("version"),
                next((s for s in sources if s), None),
                next((t for t in times if t), None),
                _sarif_results(run, rules),
                False if False in ended else True if ended and all(e is True for e in ended) else None,
            )
        )
    return reports


def _sarif_results(run: dict[str, Any], rules: dict[str, dict[str, Any]]) -> Iterator[object]:
    for entry in _list(run.get("results")):
        result = _map(entry)
        if result.get("kind", "fail") not in ("fail", "open", "review"):
            continue  # passed, or did not apply
        rule_id = result.get("ruleId") or _map(result.get("rule")).get("id")
        rule = rules.get(rule_id, {}) if isinstance(rule_id, str) else {}
        location = _map(_map(next(iter(_list(result.get("locations"))), None)).get("physicalLocation"))
        # Never the message of a result: it can quote the code or the secret that was found.
        title = _map(rule.get("shortDescription")).get("text") or rule.get("name")
        yield _finding(
            rule_id,
            _sarif_severity(result, rule),
            title=title,
            place=_map(location.get("artifactLocation")).get("uri"),
            line=_map(location.get("region")).get("startLine"),
        )


def _sarif_severity(result: dict[str, Any], rule: dict[str, Any]) -> str:
    score = _map(result.get("properties")).get("security-severity") or _map(rule.get("properties")).get(
        "security-severity"
    )
    try:
        points = float(score) if isinstance(score, (str, int, float)) else -1.0
    except (ValueError, OverflowError):
        points = -1.0
    for least, name in ((9.0, "critical"), (7.0, "high"), (4.0, "medium"), (0.1, "low")):
        if least <= points <= 10:
            return name
    level = result.get("level") or _map(rule.get("defaultConfiguration")).get("level") or "warning"
    return _LEVELS.get(level, "unknown") if isinstance(level, str) else "unknown"


# ---------- Trivy ----------


def _trivy(document: dict[str, Any]) -> list[dict[str, Any]]:
    return [
        _report(
            "trivy",
            "Trivy",
            _map(document.get("Trivy")).get("Version"),
            document.get("ArtifactName"),
            document.get("CreatedAt"),
            _trivy_results(document),
        )
    ]


# "Packages" are what was looked at, not findings.
_TRIVY_READ = {"Target", "Class", "Type", "Packages", "Vulnerabilities", "Misconfigurations", "Secrets"}


def _trivy_results(document: dict[str, Any]) -> Iterator[object]:
    for entry in _list(document.get("Results")):
        result = _map(entry)
        place = result.get("Target")
        for item in map(_map, _list(result.get("Vulnerabilities"))):
            yield _finding(
                item.get("VulnerabilityID"),
                _severity(item.get("Severity")),
                title=item.get("Title"),
                component=item.get("PkgName"),
                componentVersion=item.get("InstalledVersion"),
                fixedVersion=item.get("FixedVersion"),
                place=place,
            )
        for item in map(_map, _list(result.get("Misconfigurations"))):
            if item.get("Status", "FAIL") != "FAIL":
                continue
            yield _finding(
                item.get("ID"),
                _severity(item.get("Severity")),
                title=item.get("Title"),
                place=place,
                line=_map(item.get("CauseMetadata")).get("StartLine"),
            )
        for item in map(_map, _list(result.get("Secrets"))):
            yield _finding(
                item.get("RuleID"),
                _severity(item.get("Severity")),
                title=item.get("Title"),
                place=place,
                line=item.get("StartLine"),
            )
        # Findings of a kind that is not read here, for example about licences.
        for kind in result.keys() - _TRIVY_READ:
            yield from (_NOT_UNDERSTOOD for _ in _list(result[kind]))


# ---------- CycloneDX ----------


def _cyclonedx(document: dict[str, Any]) -> list[dict[str, Any]]:
    about = _map(document.get("metadata"))
    tools = about.get("tools")
    tool = _map(next(iter(_list(_map(tools).get("components") if isinstance(tools, dict) else tools)), None))
    subject = _map(about.get("component"))
    names: dict[str, tuple[object, object]] = {}
    parts: list[str] = []
    components = [_map(c) for c in _list(document.get("components"))]
    for part in components:
        reference = part.get("bom-ref")
        if isinstance(reference, str):
            names[reference] = (part.get("name"), part.get("version"))
        label = " ".join(t for t in (_text(part.get("name"), 300), _text(part.get("version"), 100)) if t)
        if label and len(parts) < MAX_PARTS:
            parts.append(label)
    report = _report(
        "cyclonedx",
        tool.get("name"),
        tool.get("version"),
        " ".join(t for t in (_text(subject.get("name"), 300), _text(subject.get("version"), 100)) if t),
        about.get("timestamp"),
        _cyclonedx_findings(document, names),
    )
    report["components"] = len(components)
    report["parts"] = parts
    return [report]


def _cyclonedx_findings(
    document: dict[str, Any], names: dict[str, tuple[object, object]]
) -> Iterator[object]:
    for item in map(_map, _list(document.get("vulnerabilities"))):
        rated = [_severity(_map(r).get("severity")) for r in _list(item.get("ratings"))]
        severity = min(rated, key=SEVERITIES.index) if rated else "unknown"
        affected = [_map(a).get("ref") for a in _list(item.get("affects"))] or [None]
        for reference in affected:
            name, version = (
                names.get(reference, (reference, None)) if isinstance(reference, str) else (None, None)
            )
            yield _finding(item.get("id"), severity, component=name, componentVersion=version)


# ---------- Our own security tests ----------


def _security_test(document: dict[str, Any]) -> list[dict[str, Any]]:
    """That the file says so does not make it one: Core knows which file came from the testing service."""
    report = _report(
        "security_test",
        document.get("tool"),
        document.get("toolVersion"),
        document.get("target"),
        document.get("endedAt"),
        (
            _finding(
                item.get("rule"),
                _severity(item.get("severity")),
                title=item.get("title"),
                place=item.get("place"),
            )
            for item in map(_map, _list(document.get("findings")))
        ),
        True,  # the service hands in nothing for a test that did not finish
    )
    for key in ("withoutFinding", "notCovered"):
        report[key] = [t for t in (_text(v, 300) for v in _list(document.get(key))[:100]) if t]
    report["test"] = _text(document.get("test"), 100)
    report["meaning"] = _text(document.get("meaning"), 500)
    return [report]


# ---------- Both ends ----------


def _reader(document: dict[str, Any]) -> Callable[[dict[str, Any]], list[dict[str, Any]]] | None:
    if document.get("format") == OWN_FORMAT:
        return _security_test
    if isinstance(document.get("runs"), list) and str(document.get("version", "")).startswith("2."):
        return _sarif
    if document.get("bomFormat") == "CycloneDX":
        return _cyclonedx
    if "SchemaVersion" in document and "ArtifactName" in document:
        return _trivy
    return None


def reduce(value: object) -> object:
    """The reduced report, or the value itself if it is no report of a scanner that is known here."""
    if not isinstance(value, dict):
        return value
    reader = _reader(value)
    return value if reader is None else {KEY: reader(value)}


def count(units: list[dict[str, Any]]) -> int:
    """How many reports the units of a file hold."""
    return sum(len(_list(_map(u.get("content")).get(KEY))) for u in units)


def reports(document: dict[str, Any]) -> list[dict[str, Any]]:
    """The reports in a cleaned document as Core's intake takes them. DLP may have replaced any value, and a
    file may imitate the reduced form, so every value is checked again."""
    found: list[dict[str, Any]] = []
    left = MAX_FINDINGS_TOTAL
    room = MAX_BYTES
    for unit in _list(document.get("units")):
        content = _map(_map(unit).get("content"))
        if set(content) != {KEY}:
            continue
        for report in map(_map, _list(content[KEY])):
            if len(found) == MAX_REPORTS or report.get("format") not in FORMATS:
                break
            items: list[dict[str, Any]] = []
            unclear = _count(report.get("notUnderstood")) or 0
            for item in map(_item, _list(report.get("items"))[: min(MAX_FINDINGS, left)]):
                if item is None:
                    unclear += 1
                    continue
                room -= len(json.dumps(item))
                if room < 0:
                    break
                items.append(item)
            completed = report.get("completed")
            left -= len(items)
            found.append(
                {
                    "format": report["format"],
                    "tool": _checked(report.get("tool"), 200),
                    "toolVersion": _checked(report.get("toolVersion"), 200),
                    "target": _checked(report.get("target"), 500),
                    "scannedAt": _time(report.get("scannedAt")),
                    "completed": completed if isinstance(completed, bool) else None,
                    "components": _count(report.get("components")),
                    "findings": max(_count(report.get("findings")) or 0, len(items)),
                    "notUnderstood": min(unclear, 2**31 - 1),
                    "items": items,
                }
            )
    return found


def _item(value: object) -> dict[str, Any] | None:
    item = _map(value)
    values = {key: _checked(item.get(key), limit) for key, limit in _LIMITS.items()}
    if not item:
        return None
    # DLP took the name away or made it too long: how severe it is and where stay visible.
    return {
        **values,
        "rule": values["rule"] or "(name removed)",
        "severity": _severity(item.get("severity")),
        "line": _line(item.get("line")),
    }
