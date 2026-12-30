"""Reports of scanners: what is kept, what is dropped, and what a file can do to it."""

from __future__ import annotations

import json
from typing import Any

import pytest

from psc_evidence.pipeline import scans
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.parser import ParseRejectedError, parse_bytes


def parse(data: bytes, content_type: str) -> dict[str, Any]:
    return parse_bytes(data, content_type, ParserLimits())


def _sarif(results: list[dict[str, Any]], **run: Any) -> dict[str, Any]:
    rule = {
        "id": "sql",
        "shortDescription": {"text": "SQL injection"},
        "properties": {"security-severity": "9.1"},
    }
    driver = {"name": "Semgrep", "semanticVersion": "1.90.0", "rules": [rule]}
    return {"version": "2.1.0", "runs": [{"tool": {"driver": driver}, "results": results, **run}]}


def _result(**more: Any) -> dict[str, Any]:
    region = {"startLine": 12, "snippet": {"text": "password = 'hunter2'"}}
    place = {"physicalLocation": {"artifactLocation": {"uri": "src/a.py"}, "region": region}}
    return {"ruleId": "sql", "message": {"text": "found hunter2"}, "locations": [place], **more}


def _reports(value: object) -> list[dict[str, Any]]:
    """Through the parser's own path, as a file."""
    document = parse(json.dumps(value).encode(), "application/json")
    return scans.reports(document)


def test_sarif_keeps_the_finding_and_drops_code_and_messages() -> None:
    report = _sarif([_result()], invocations=[{"endTimeUtc": "2026-11-03T10:00:00.123456789Z"}])
    document = parse(json.dumps(report).encode(), "application/json")
    assert "hunter2" not in json.dumps(document)
    (found,) = scans.reports(document)
    assert (found["tool"], found["toolVersion"], found["target"]) == ("Semgrep", "1.90.0", None)
    assert found["scannedAt"] == "2026-11-03T10:00:00Z"
    assert found["items"] == [
        {
            "rule": "sql",
            "title": "SQL injection",
            "severity": "critical",
            "component": None,
            "componentVersion": None,
            "fixedVersion": None,
            "place": "src/a.py",
            "line": 12,
        }
    ]


def test_sarif_without_a_result_that_failed_has_no_finding() -> None:
    (found,) = _reports(_sarif([_result(kind="pass"), _result(kind="notApplicable")]))
    assert found["findings"] == 0


@pytest.mark.parametrize(
    ("level", "severity"),
    [("error", "high"), ("warning", "medium"), ("note", "low"), ("none", "info"), (7, "unknown")],
)
def test_sarif_level_without_a_score(level: object, severity: str) -> None:
    (found,) = _reports(_sarif([_result(ruleId="other", level=level)]))
    assert found["items"][0]["severity"] == severity


def test_trivy_lists_packages_settings_and_secrets_without_the_match() -> None:
    (found,) = _reports(
        {
            "SchemaVersion": 2,
            "ArtifactName": "shop:1.4",
            "CreatedAt": "2026-11-03T10:00:00+02:00",
            "Results": [
                {
                    "Target": "package-lock.json",
                    "Vulnerabilities": [
                        {
                            "VulnerabilityID": "CVE-2026-0001",
                            "PkgName": "left",
                            "InstalledVersion": "1.0",
                            "FixedVersion": "1.1",
                            "Severity": "LOW",
                        },
                        {"PkgName": "nameless"},
                    ],
                    "Misconfigurations": [
                        {"ID": "DS002", "Severity": "HIGH", "Status": "FAIL"},
                        {"ID": "DS003", "Severity": "HIGH", "Status": "PASS"},
                    ],
                    "Secrets": [
                        {
                            "RuleID": "key",
                            "Severity": "CRITICAL",
                            "Match": "hunter2",
                            "Code": {},
                            "StartLine": 3,
                        }
                    ],
                }
            ],
        }
    )
    assert found["target"] == "shop:1.4"
    assert found["scannedAt"] == "2026-11-03T08:00:00Z"
    assert [i["rule"] for i in found["items"]] == ["key", "DS002", "CVE-2026-0001"]
    assert (found["findings"], found["notUnderstood"]) == (3, 1)
    assert "hunter2" not in json.dumps(found)


def test_cyclonedx_names_the_affected_component() -> None:
    (found,) = _reports(
        {
            "bomFormat": "CycloneDX",
            "metadata": {
                "timestamp": "2026-11-03T10:00:00Z",
                "tools": {"components": [{"name": "syft", "version": "1.2"}]},
                "component": {"name": "shop", "version": "1.4"},
            },
            "components": [{"bom-ref": "a", "name": "left", "version": "1.0"}, {"name": "right"}],
            "vulnerabilities": [
                {
                    "id": "CVE-1",
                    "ratings": [{"severity": "low"}, {"severity": "high"}],
                    "affects": [{"ref": "a"}],
                }
            ],
        }
    )
    assert (found["tool"], found["target"], found["components"]) == ("syft", "shop 1.4", 2)
    assert found["items"][0]["component"] == "left"
    assert found["items"][0]["severity"] == "high"


def test_another_json_file_stays_as_it_is() -> None:
    value = {"version": "2", "settings": [1, 2]}
    assert parse(json.dumps(value).encode(), "application/json")["units"][0]["content"] == value
    assert _reports(value) == []


@pytest.mark.parametrize(
    "value",
    [
        {
            "version": "2.1.0",
            "runs": [None, 1, {"tool": 5, "results": [None, {"ruleId": 5}, {"locations": 3}]}],
        },
        {"SchemaVersion": 2, "ArtifactName": [], "Results": {"a": 1}},
        {"SchemaVersion": 2, "ArtifactName": "x", "Results": [{"Vulnerabilities": [3, {"Severity": {}}]}]},
        {"bomFormat": "CycloneDX", "metadata": 4, "components": "x", "vulnerabilities": [{"affects": [1]}]},
    ],
)
def test_a_broken_report_is_no_error(value: object) -> None:
    for report in _reports(value):
        assert report["items"] == []


@pytest.mark.parametrize(
    "when", ["2026-11-03T10:00:00", "3026-01-01T00:00:00Z", "0001-01-01T00:00:00+23:00", "soon", 5, None]
)
def test_a_time_that_cannot_be_right_is_unknown(when: object) -> None:
    (found,) = _reports({"SchemaVersion": 2, "ArtifactName": "x", "CreatedAt": when})
    assert found["scannedAt"] is None


def test_the_most_severe_are_kept_and_all_are_counted() -> None:
    many = [_result(ruleId="other", level="note") for _ in range(scans.MAX_FINDINGS + 10)]
    (found,) = _reports(_sarif([*many, _result()]))
    assert found["findings"] == scans.MAX_FINDINGS + 11
    assert len(found["items"]) == scans.MAX_FINDINGS
    assert found["items"][0]["severity"] == "critical"


def test_a_file_that_imitates_the_reduced_form_is_checked_and_limited() -> None:
    item = {"rule": "r" * 200, "severity": "deadly", "title": "\u20ac" * 300, "place": "p" * 501, "line": -1}
    broken = [{**item, "rule": rule} for rule in ("r" * 201, " r", "a\x01b", "", None, 5)]
    report = {
        "format": "sarif",
        "findings": -5,
        "items": [None, *broken, *[item] * 5000],
        "completed": "no",
        "scannedAt": "x",
        "extra": 1,
    }
    found = scans.reports({"units": [{"content": {scans.KEY: [report] * 50}}]})
    assert len(found) <= scans.MAX_REPORTS
    assert len(json.dumps(found)) < 1024 * 1024
    assert (found[0]["notUnderstood"], found[0]["completed"]) == (1, None)
    assert {f["rule"] for f in found[0]["items"][: len(broken)]} == {"(name removed)"}
    first = found[0]["items"][len(broken)]
    assert (len(first["title"]), first["severity"], first["line"], first["place"]) == (
        300,
        "unknown",
        None,
        None,
    )


# ---------- Before and after DLP (review of M6) ----------
CARD = "4111111111111111"


@pytest.mark.parametrize("before", range(270, 301))
@pytest.mark.parametrize("card", [CARD, "4111 1111 1111 1111", "4111-1111-1111-1111"])
def test_a_card_number_is_never_cut_into_a_part_that_dlp_does_not_see(before: int, card: str) -> None:
    rule = {"id": "sql", "shortDescription": {"text": "a" * (before - 1) + " " + card + " more text" * 5}}
    report = _sarif([_result()])
    report["runs"][0]["tool"]["driver"]["rules"] = [rule]
    (found,) = _reports(report)
    title = found["items"][0]["title"]
    assert len(title) <= 300
    digits = sum(c.isdigit() for c in title)
    assert digits in (0, 16)


def test_nothing_is_changed_after_dlp() -> None:
    """A card number with invisible characters in it does not become readable behind DLP's back."""
    hidden = "\x01".join(CARD[i : i + 4] for i in range(0, 16, 4))
    item = {"rule": "x", "severity": "low", "title": hidden, "place": hidden}
    (found,) = _reports({scans.KEY: [{"format": "sarif", "tool": hidden, "items": [item]}]})
    assert "4111" not in json.dumps(found)


def test_text_is_measured_as_core_measures_it() -> None:
    report = _sarif([_result()])
    report["runs"][0]["tool"]["driver"]["rules"] = [{"id": "sql", "name": "word \U0001f600 " * 100}]
    (found,) = _reports(report)
    title = found["items"][0]["title"]
    assert 200 < len(title.encode("utf-16-le")) // 2 <= 300


# ---------- What is missing is said ----------


@pytest.mark.parametrize(
    ("invocations", "completed"),
    [
        ([], None),
        ([{"executionSuccessful": True}], True),
        ([{"executionSuccessful": True}, {"executionSuccessful": False}], False),
        ([{"executionSuccessful": True}, {}], None),
    ],
)
def test_a_scan_that_did_not_finish_says_so(invocations: list[Any], completed: bool | None) -> None:
    (found,) = _reports(_sarif([], invocations=invocations))
    assert found["completed"] is completed


def test_a_file_with_too_many_reports_is_rejected() -> None:
    report = _sarif([])
    report["runs"] = report["runs"] * scans.MAX_REPORTS
    assert len(_reports(report)) == scans.MAX_REPORTS
    report["runs"].append(report["runs"][0])
    with pytest.raises(ParseRejectedError, match="too_large"):
        _reports(report)


def test_findings_of_an_unknown_kind_are_counted() -> None:
    result = {"Target": "x", "Packages": [{}], "Licenses": [{"Name": "GPL"}, {"Name": "MIT"}]}
    (found,) = _reports({"SchemaVersion": 2, "ArtifactName": "x", "Results": [result]})
    assert (found["findings"], found["notUnderstood"]) == (0, 2)


def _own_test(**more: Any) -> dict[str, Any]:
    finding = {
        "rule": "psc-header-csp",
        "severity": "medium",
        "title": "Content-Security-Policy is missing",
        "place": "/",
        "evidence": "password = hunter2",
    }
    return {
        "format": "psc-security-test-1",
        "test": "SDS-T-TLS",
        "tool": "psc-web-check",
        "toolVersion": "psc-web-check-1.0.0",
        "target": "https://practice.psc.test:8443",
        "endedAt": "2026-12-01T10:00:00Z",
        "findings": [finding],
        "withoutFinding": ["psc-certificate-expiry"],
        "notCovered": ["Pages other than the start page"],
        "meaning": "No finding does not mean that a requirement is met.",
        "somethingElse": "hunter2",
        **more,
    }


def test_our_own_test_keeps_its_findings_and_its_limits() -> None:
    document = parse(json.dumps(_own_test()).encode(), "application/json")
    text = json.dumps(document)
    assert "hunter2" not in text
    assert "Pages other than the start page" in text and "No finding does not mean" in text
    (found,) = scans.reports(document)
    assert (found["format"], found["tool"], found["completed"]) == ("security_test", "psc-web-check", True)
    assert (found["target"], found["scannedAt"]) == ("https://practice.psc.test:8443", "2026-12-01T10:00:00Z")
    assert [(i["rule"], i["severity"], i["place"]) for i in found["items"]] == [
        ("psc-header-csp", "medium", "/")
    ]


def test_a_broken_result_of_a_test_is_not_a_result_without_findings() -> None:
    (found,) = _reports(
        _own_test(findings=[{"severity": "high"}, "text", {"rule": "a", "severity": "worst"}])
    )
    assert found["notUnderstood"] == 2 and found["findings"] == 1
    assert found["items"][0]["severity"] == "unknown"
    (found,) = _reports(_own_test(findings="none", endedAt="2999-01-01T00:00:00Z", tool=7))
    assert found["scannedAt"] is None and found["tool"] is None
