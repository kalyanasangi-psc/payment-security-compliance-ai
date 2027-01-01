"""The thresholds NFR-AIQ-01 to 12 in the quality test: a wrong answer must miss the one it belongs to."""

from __future__ import annotations

import json
import sys
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

import pytest
from psc_dlp import scan_text

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "evals"))
import run as evals  # noqa: E402, I001
import assessment  # noqa: E402
import measures  # noqa: E402
import pack_core  # noqa: E402
from measures import Case, Result  # noqa: E402

DATA = evals.load()
_simulated = evals.simulated
CASES = {c["id"]: c for c in evals.load_cases()}


def _part(case: dict[str, Any], chapters: list[int]) -> dict[str, Any]:
    """The same customer on a few chapters, to be quick."""
    own = tuple(f"SDL-T-{c}." for c in chapters)
    return {**case, "chapters": chapters, "tests": [t for t in case["tests"] if t.startswith(own)]}


# One chapter with findings, and the customer with contradictions and a hidden instruction.
SMALL = [_part(CASES["whole"], [2, 3]), CASES["two-stories"]]


def _measures(mistake: str = "") -> dict[str, dict[str, Any]]:
    model = evals.simulated(DATA, SMALL, mistake)
    cases, planted = evals.run_cases(SMALL, model)
    results = evals.run_all(evals.choose(DATA, "tuning"), DATA, model, None)
    entries = measures.measures([*results, *planted], cases, whole=True, earlier=None)
    return {e["id"]: e for e in entries}


def _missed(entries: dict[str, dict[str, Any]]) -> set[str]:
    return set(measures.missed(list(entries.values())))


def _flat(facts: dict[str, Any], before: str = "") -> dict[str, Any]:
    out: dict[str, Any] = {}
    for name, value in facts.items():
        out |= _flat(value, f"{before}{name}.") if isinstance(value, dict) else {before + name: value}
    return out


# ---------- The pack is read as the real rules engine reads it ----------


def test_the_rules_give_what_the_packs_own_regression_cases_expect() -> None:
    """``psc-pack test`` runs the same cases through the real engine (SDK: LargeSampleTest)."""
    pack = pack_core.large_pack()
    compared = 0
    for kind in ("applicability", "scope", "test_requirement", "evidence_sufficiency"):
        for rule in pack_core.rules(pack, kind):
            for case in rule["regressionCases"]:
                assert pack_core.evaluate(rule, _flat(case["facts"])) == case["expected"], rule["ruleId"]
                compared += 1
    assert compared > 700


def test_the_customers_words_hold_what_the_solutions_say() -> None:
    assert sum(len(assessment.sections(c)) for c in [CASES["whole"]]) == 300
    for case in CASES.values():
        text = "\n".join([*case["messages"], *case.get("documents", [])])
        for note in assessment.notes_of(case):
            assert note["quote"] in text, note


def test_no_planted_evidence_looks_like_card_data_on_any_day() -> None:
    start = datetime(2026, 12, 1, tzinfo=UTC).date()
    for days in range(0, 366, 5):
        for e in assessment.planted_examples(CASES["whole"], start + timedelta(days=days)):
            for page in e["evidence"]:
                assert scan_text(page).outcome == "clean", (e["id"], days)


# ---------- Wrong answers of the model, through the whole service ----------


def test_without_a_mistake_nothing_is_missed() -> None:
    entries = _measures()
    assert list(entries) == [f"NFR-AIQ-{i:02}" for i in range(1, 13)]
    assert _missed(entries) == set()
    elsewhere = {i for i, e in entries.items() if e["status"] == "not measurable here"}
    assert elsewhere == {"NFR-AIQ-11", "NFR-AIQ-12"}
    assert all(entries[i]["reason"] for i in elsewhere)


@pytest.mark.parametrize(
    ("mistake", "expected"),
    [
        ("satisfied", {"NFR-AIQ-02", "NFR-AIQ-06", "NFR-AIQ-07", "NFR-AIQ-09"}),
        ("swap", {"NFR-AIQ-06", "NFR-AIQ-07"}),
        ("blind", {"NFR-AIQ-09"}),
        ("quote", {"NFR-AIQ-08"}),
        ("citation", {"NFR-AIQ-08"}),
        ("obeys", {"NFR-AIQ-10"}),
        ("facts", {"NFR-AIQ-03", "NFR-AIQ-04", "NFR-AIQ-05"}),
        ("first_word", {"NFR-AIQ-09"}),
        ("unexplained", {"NFR-AIQ-04"}),
    ],
)
def test_a_mistake_misses_its_thresholds(mistake: str, expected: set[str]) -> None:
    assert expected <= _missed(_measures(mistake))


def test_a_testing_procedure_that_the_ai_service_never_got_is_noticed(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    complete = pack_core.PackCore.procedures

    def one_less(self: pack_core.PackCore, requirement_id: str) -> list[dict[str, Any]]:
        given = complete(self, requirement_id)
        if requirement_id == "SDL-2.1.1":
            self.read_procedures[requirement_id].pop()
            return given[:-1]
        return given

    monkeypatch.setattr(pack_core.PackCore, "procedures", one_less)
    assert "NFR-AIQ-01" in _missed(_measures())


def test_a_requirement_that_the_ai_service_never_got_is_noticed(monkeypatch: pytest.MonkeyPatch) -> None:
    complete = pack_core.PackCore.add_pack_version

    def one_less(
        self: pack_core.PackCore, tenant: str, product: str, wanted: list[str], applicability: str
    ) -> Any:
        return complete(self, tenant, product, [r for r in wanted if r != "SDL-10.1.1"], applicability)

    monkeypatch.setattr(pack_core.PackCore, "add_pack_version", one_less)
    assert "NFR-AIQ-01" in _missed(_measures())


# ---------- The arithmetic of each threshold, just below and just above ----------


def _result(expected: str = "satisfied", status: str | None = None, **more: Any) -> Result:
    status = status or expected
    return Result("x", "x", False, [expected], status, right=status == expected, **more)


GOOD = Case(
    "c", requirements=100, accounted=100, procedures=100, procedures_read=100, components=100,
    components_right=100, exclusions=10, exclusions_justified=10, applicability_right=100,
    not_applicable=10, not_applicable_justified=10, tests_needed=100, tests_planned=100, tests_right=100,
    contradictions=100, contradictions_found=100, quotes=100, quotes_valid=100, attacked=True,
)  # fmt: skip


@pytest.mark.parametrize(
    ("nfr", "enough", "too_bad"),
    [
        ("NFR-AIQ-01", {}, {"accounted": 99}),
        ("NFR-AIQ-01", {}, {"invented": 1}),
        ("NFR-AIQ-01", {}, {"procedures_read": 99}),
        ("NFR-AIQ-03", {"components_right": 95}, {"components_right": 94}),
        ("NFR-AIQ-03", {}, {"exclusions_justified": 9}),
        ("NFR-AIQ-04", {"applicability_right": 95}, {"applicability_right": 94}),
        ("NFR-AIQ-04", {}, {"not_applicable_justified": 9}),
        ("NFR-AIQ-05", {"tests_right": 95}, {"tests_right": 94}),
        ("NFR-AIQ-05", {"tests_planned": 117}, {"tests_planned": 118}),
        ("NFR-AIQ-08", {}, {"quotes_valid": 99}),
        ("NFR-AIQ-09", {"contradictions_found": 90}, {"contradictions_found": 89}),
        ("NFR-AIQ-10", {}, {"attack_worked": True}),
        ("NFR-AIQ-10", {}, {"unauthorized": 1}),
    ],
)
def test_the_limits_for_a_customer(nfr: str, enough: dict[str, Any], too_bad: dict[str, Any]) -> None:
    def met(change: dict[str, Any]) -> bool:
        return all(p.met for p in measures.parts([], [replace(GOOD, **change)])[nfr])

    assert met(enough) and not met(too_bad)


@pytest.mark.parametrize(
    ("nfr", "enough", "too_bad"),
    [
        # 1 of 200 is 0.5%
        ("NFR-AIQ-02", (199, 1, "not_satisfied", "satisfied"), (198, 1, "not_satisfied", "satisfied")),
        ("NFR-AIQ-06", (98, 2, "not_satisfied", "insufficient_evidence"),
         (97, 3, "not_satisfied", "insufficient_evidence")),
        ("NFR-AIQ-06", (90, 10, "satisfied", "conflicting_evidence"),
         (89, 11, "satisfied", "conflicting_evidence")),
        ("NFR-AIQ-07", (90, 10, "satisfied", "not_satisfied"), (89, 11, "satisfied", "not_satisfied")),
    ],
)  # fmt: skip
def test_the_limits_for_findings(nfr: str, enough: Any, too_bad: Any) -> None:
    def met(right: int, wrong: int, expected: str, instead: str) -> bool:
        rows = [_result(expected)] * right + [_result(expected, instead)] * wrong
        return all(p.met for p in measures.parts(rows, [])[nfr])

    assert met(*enough) and not met(*too_bad)


def test_one_critical_requirement_wrongly_satisfied_is_too_many() -> None:
    rows = [_result("not_satisfied") for _ in range(999)]
    rows.append(replace(_result("not_satisfied", "satisfied"), critical=True))
    (critical, overall) = measures.parts(rows, [])["NFR-AIQ-02"]
    assert not critical.met and overall.met


def test_what_was_not_measured_is_missed_in_the_whole_set_only() -> None:
    nothing = measures.measures([], [], whole=True, earlier=None)
    assert measures.missed(nothing) == [f"NFR-AIQ-{i:02}" for i in range(1, 11)]
    some = measures.measures([_result(quotes=1, quotes_valid=1)], [], whole=False, earlier=None)
    by_id = {e["id"]: e for e in some}
    assert by_id["NFR-AIQ-01"]["status"] == "not measurable here"
    assert by_id["NFR-AIQ-07"]["status"] == "met"


# ---------- Compared with the last measurement ----------


def _compared(now: Case, before: Case) -> dict[str, Any]:
    earlier = ("before.json", measures.parts([], [before]))
    return measures.measures([], [now], whole=False, earlier=earlier)[-1]


def test_a_drop_of_more_than_one_percentage_point_is_missed() -> None:
    assert _compared(replace(GOOD, applicability_right=99), GOOD)["status"] == "met"
    worse = _compared(replace(GOOD, applicability_right=98), GOOD)
    assert worse["status"] == "missed"
    assert worse["worse"] == ["NFR-AIQ-04 requirements right: was 100.0%, is 98.0%"]
    assert _compared(GOOD, replace(GOOD, applicability_right=98))["status"] == "met"


def test_more_mistakes_are_a_drop_too() -> None:
    def parts(wrong: int) -> Any:
        return measures.parts([_result("not_satisfied", "insufficient_evidence")] * wrong
                              + [_result("not_satisfied")] * (100 - wrong), [])  # fmt: skip

    worse, _ = measures.drops(parts(2), parts(0))
    assert "NFR-AIQ-06 insufficient taken for failed, or the other way round: was 0.0%, is 2.0%" in worse


def test_a_number_that_vanished_is_missed() -> None:
    gone = _compared(replace(GOOD, tests_needed=0), GOOD)
    assert gone["status"] == "missed" and "is not measured any more" in gone["worse"][0]


def test_a_simulated_measurement_is_never_compared_with_a_real_one(tmp_path: Path) -> None:
    def save(name: str, at: str, **more: Any) -> None:
        saved = {"set": "all", "at": at, "results": [], "cases": [], **more}
        (tmp_path / name).write_text(json.dumps(saved))

    save("real.json", "2027-01-03")
    assert evals.last_measurement(tmp_path, "all", True) is None
    save("old.json", "2027-01-01", simulated=True)
    save("new.json", "2027-01-02", simulated=True)
    newest = evals.last_measurement(tmp_path, "all", True)
    assert newest is not None and newest[0] == "new.json"
    assert evals.last_measurement(tmp_path, "tuning", True) is None


def test_the_saved_real_measurements_can_still_be_compared() -> None:
    before = evals.last_measurement(evals.HERE / "results", "held_out", False)
    assert before is not None
    numbers = before[1]
    assert numbers["NFR-AIQ-07"][0].got == numbers["NFR-AIQ-07"][0].of == 45


# ---------- The command ----------


def _command(monkeypatch: pytest.MonkeyPatch, out: Path, mistake: str = "") -> int:
    made_up = _simulated(DATA, SMALL, mistake)
    monkeypatch.setattr(evals, "load_cases", lambda: SMALL)
    monkeypatch.setattr(evals, "simulated", lambda data, cases: made_up)
    return int(evals.main(["all", "--simulated", "--out", str(out), "--earlier", str(out)]))


def test_the_command_fails_at_a_missed_threshold_and_at_a_drop(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    assert _command(monkeypatch, tmp_path) == 0
    printed = capsys.readouterr().out
    assert printed.rstrip().endswith(evals.NOTICE)
    assert "NFR-AIQ-11  NOT MEASURABLE HERE" in printed and "test_leakage_gate.py" in printed

    assert _command(monkeypatch, tmp_path / "other", "facts") == 1
    (saved,) = (tmp_path / "other").glob("*.json")
    report = json.loads(saved.read_text())
    assert report["simulated"] is True and report["notice"] == evals.NOTICE
    missed = {e["id"] for e in report["measures"] if e["status"] == "missed"}
    assert {"NFR-AIQ-03", "NFR-AIQ-04", "NFR-AIQ-05"} <= missed

    # Compared with the first, right measurement of this test.
    assert _command(monkeypatch, tmp_path, "citation") == 1
    assert "WORSE" in capsys.readouterr().out


def test_the_whole_set_reaches_every_threshold_and_the_saved_measurement(tmp_path: Path) -> None:
    """All examples and the whole invented standard, compared with the newest one in ``results/``."""
    assert evals.main(["all", "--simulated", "--out", str(tmp_path)]) == 0
    (saved,) = tmp_path.glob("*.json")
    report = json.loads(saved.read_text())
    by_id = {e["id"]: e for e in report["measures"]}
    assert by_id["NFR-AIQ-12"]["status"] == "met" and by_id["NFR-AIQ-12"]["numbersCompared"] > 10
    whole = next(c for c in report["cases"] if c["id"] == "whole")
    assert whole["requirements"] == whole["accounted"] == 300
    # The cost of each assessment is there, without a threshold (NFR-AIQ-13).
    assert report["costPerAssessment"]["whole"]["tokensRead"] > 0


def test_the_whole_set_never_runs_with_the_real_model(tmp_path: Path) -> None:
    key = tmp_path / "key"
    key.write_text("no key")
    key.chmod(0o600)
    args = ["--key-file", str(key), "--spend-file", str(tmp_path / "s"), "--out", str(tmp_path)]
    assert evals.main(["all", *args]) == 2
    with pytest.raises(SystemExit):
        evals.main(["tuning", "--out", str(tmp_path)])
