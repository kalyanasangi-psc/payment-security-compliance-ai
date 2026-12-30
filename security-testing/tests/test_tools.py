"""What counts as a complete run, and what a run that is not complete becomes: never a result."""

from __future__ import annotations

import json
from typing import Any

import pytest

from psc_testing.containers import BlockedError, Cell, Docker, StillThereError, new_enough
from psc_testing.tools import MAX_FINDINGS, TOOLS, Outcome, Target

TARGET = Target("practice.psc.test", 8443)


def zap(
    code: int = 0,
    spider: str = "00:00:07",
    wait: str = "00:00:01",
    end: str = "Automation plan succeeded!",
    alerts: list[dict[str, Any]] | None = None,
) -> bytes:
    said = f"""exit {code}
Job spider set maxDuration = 3
Job passiveScan-wait set maxDuration = 1
Job passiveScan-config finished, time taken: 00:00:00
Job spider finished, time taken: {spider}
Job passiveScan-wait finished, time taken: {wait}
Job report finished, time taken: 00:00:00
{end}
REPORT
"""
    report = {"@version": "2.17.1", "site": [{"@host": TARGET.host, "alerts": alerts or []}]}
    return said.encode() + json.dumps(report).encode()


def alert(risk: str = "2", pages: int = 1) -> dict[str, Any]:
    uris = [{"uri": f"https://practice.psc.test:8443/{n}?token=x"} for n in range(pages)]
    return {"alertRef": "10038-1", "riskcode": risk, "name": "Missing header", "instances": uris}


def read(raw: bytes) -> Outcome:
    return TOOLS["zap"].read(raw, TARGET)


def test_a_complete_run_lists_every_finding() -> None:
    found = read(zap(alerts=[alert(pages=3)]))
    assert [f["place"] for f in found.findings] == ["/0", "/1", "/2"] and found.not_covered == []


@pytest.mark.parametrize("late", [{"spider": "00:03:00"}, {"spider": "00:02:59"}, {"wait": "00:01:00"}])
def test_a_job_that_ran_out_of_time_is_not_complete(late: dict[str, str]) -> None:
    assert read(zap(**late)).not_covered != []  # type: ignore[arg-type]


def test_more_findings_than_can_be_kept_are_not_complete() -> None:
    assert read(zap(alerts=[alert(pages=MAX_FINDINGS)])).not_covered == []
    assert read(zap(alerts=[alert(pages=MAX_FINDINGS + 1)])).not_covered != []


@pytest.mark.parametrize(
    "raw",
    [
        zap(code=1),
        zap(end="Automation plan failures:"),
        zap(alerts=[alert(risk="7")]),
        zap().replace(b"Job spider finished", b"Job spider stopped"),
        zap().replace(b"REPORT", b""),
        zap().partition(b"REPORT\n")[2],
    ],
)
def test_what_zap_did_not_do_is_an_error(raw: bytes) -> None:
    with pytest.raises(BlockedError) as refused:
        read(raw)
    assert refused.value.reason == "tool_failed"


@pytest.mark.parametrize("missing", ["findings", "passed", "notChecked"])
def test_a_report_of_our_check_without_a_part_is_an_error(missing: str) -> None:
    whole = {"version": "x", "findings": [], "passed": ["a"], "notChecked": []}
    assert TOOLS["psc-web-check"].read(json.dumps(whole).encode(), TARGET).checks == ["a"]
    del whole[missing]
    with pytest.raises(BlockedError):
        TOOLS["psc-web-check"].read(json.dumps(whole).encode(), TARGET)


class FakeDocker(Docker):
    def __init__(self, answer: str | None) -> None:
        super().__init__()
        self.answer = answer

    def run(self, *arguments: str, seconds: float = 60.0) -> str:
        if self.answer is None:
            raise BlockedError("isolation_failed")
        return self.answer


@pytest.mark.parametrize("left", ["4f1c\n", None])
def test_a_container_that_stays_or_cannot_be_seen_is_an_alarm(left: str | None) -> None:
    with pytest.raises(StillThereError):
        Cell(FakeDocker(left), "psc", "a", "net", "site").remove()
    Cell(FakeDocker(""), "psc", "a", "net", "site").remove()


@pytest.mark.parametrize(
    ("version", "good"), [("29.5.2\n", True), ("28.0.0", True), ("27.5.1", False), ("", False)]
)
def test_an_old_docker_is_refused(version: str, good: bool) -> None:
    if good:
        new_enough(FakeDocker(version))
        return
    with pytest.raises(BlockedError):
        new_enough(FakeDocker(version))
