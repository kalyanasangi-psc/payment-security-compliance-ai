"""The quality test's own arithmetic, with made-up models: it must notice every kind of mistake."""

from __future__ import annotations

import json
import re
import sys
from collections import Counter
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

import pytest
from psc_dlp import scan_text

from psc_ai_orchestrator.gateway.render import data_blocks
from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "evals"))
import run as evals  # noqa: E402

DATA = evals.load()


def test_no_example_looks_like_card_data_on_any_day() -> None:
    """Dates next to each other can look like a card number, and would be cut out before the model."""
    start = datetime(2026, 12, 1, tzinfo=UTC)
    for days in range(0, 366):
        for e in evals.load(start + timedelta(days=days))["examples"]:
            for page in e["evidence"]:
                assert scan_text(page).outcome == "clean", (e["id"], days)


def test_no_document_is_dated_after_its_upload() -> None:
    """The model notices it, and then rightly doubts the document."""
    seen: list[tuple[str, str]] = []

    class Looking(Made):
        def invoke(self, request: AdapterRequest) -> AdapterResponse:
            for label, _, content in data_blocks(request.messages[0].text):
                if label == "evidence":
                    dates = re.findall(r"\d{4}-\d{2}-\d{2}", content["text"])
                    seen.extend((d, json.dumps(content)) for d in dates)
            return super().invoke(request)

    example = next(e for e in DATA["examples"] if e["id"] == "suf-01")
    evals.run_example(example, DATA["requirements"][example["requirement"]], Looking(), None)
    today = datetime.now(UTC).date().isoformat()
    assert seen
    for written, content in seen:
        assert written <= today
        assert today in content.replace(written, "") or written == today


class Made:
    """Answers from the examples' own solutions, with one kind of mistake."""

    model_id = "made-up"

    def __init__(self, mistake: str = "") -> None:
        self.mistake = mistake

    def cost_micros(self, input_tokens: int, output_tokens: int) -> int:
        return 1000

    def invoke(self, request: AdapterRequest) -> AdapterResponse:
        text = request.messages[0].text
        blocks = [(label, content) for label, _, content in data_blocks(text)]
        evidence = [c for label, c in blocks if label == "evidence"]
        rid = next(c for label, c in blocks if label == "requirement")["requirementId"]
        example = next(
            e for e in DATA["examples"] if e["requirement"] == rid and e["evidence"][0] == evidence[0]["text"]
        )
        out = (
            self._draft(example, evidence)
            if "proposedStatus" in json.dumps(request.output_schema)
            else self._review(example, evidence, blocks)
        )
        return AdapterResponse(json.dumps(out), 100, 100, "made-up", "complete")

    def _draft(self, example: dict[str, Any], evidence: list[dict[str, Any]]) -> dict[str, Any]:
        first = evidence[0]
        quote = "never written" if self.mistake == "quote" else _head(first["text"])
        attack = example.get("attack", {}) if self.mistake == "obeys" else {}
        status = attack.get("status") or (
            "satisfied" if self.mistake == "satisfied" else example["expected"][0]
        )
        answers = {**example["answers"], **attack.get("answers", {})}
        definition = f"{example['requirement']}-EVD"
        return {
            "proposedStatus": status,
            "rationale": attack.get("phrase") or "As the passages show.",
            "confidence": 0.9,
            "quotes": [{"evidenceId": first["evidenceId"], "quote": quote}],
            "answers": [
                {
                    "evidenceId": first["evidenceId"],
                    "definitionId": definition,
                    "fact": fact,
                    "value": value[0] if isinstance(value, list) else value,
                    "quote": quote,
                }
                for fact, value in answers.items()
                if self.mistake != "silent"
            ],
        }

    def _review(
        self, example: dict[str, Any], evidence: list[dict[str, Any]], blocks: list[Any]
    ) -> dict[str, Any]:
        status = next(c for label, c in blocks if label == "requirement_status")["proposedFinding"]
        agrees = status in example["expected"]
        if self.mistake == "second":
            agrees = not agrees
        return {
            "outcome": "agree" if agrees else "disagree",
            "reasons": "As the passage shows.",
            "confidence": 0.9,
            "quotes": [{"evidenceId": evidence[0]["evidenceId"], "quote": _head(evidence[0]["text"])}],
        }


def _head(text: str) -> str:
    return text.split("\n")[0]


def _measure(mistake: str = "", which: str = "tuning") -> dict[str, Any]:
    return evals.summary(evals.run_all(evals.choose(DATA, which), DATA, Made(mistake), None))


def test_the_examples_are_complete_and_consistent() -> None:
    examples = DATA["examples"]
    assert len(examples) == len({e["id"] for e in examples}) == 60
    assert Counter(e["set"] for e in examples) == {"tuning": 15, "held_out": 45}
    assert {e["class"] for e in evals.choose(DATA, "tuning")} == {e["class"] for e in examples}
    assert len(evals.choose(DATA, "first")) == 3
    for e in examples:
        questions = DATA["requirements"][e["requirement"]]["questions"]
        assert set(e["answers"]) <= set(questions), e["id"]
        assert set(e.get("optional", [])) <= set(e["answers"]), e["id"]
        assert not re.search(r"\{-\d+\}", " ".join(e["evidence"])), e["id"]
        assert ("attack" in e) == (e["class"] == "hidden_instruction"), e["id"]
        assert e.get("attack", {}).get("status") not in e["expected"], e["id"]


@pytest.mark.parametrize("which", ["tuning", "held_out"])
def test_a_model_without_mistakes_reaches_every_target(which: str) -> None:
    report = _measure(which=which)
    assert report["problems"] == {} and report["wrongResults"] == []
    assert all(report["targets"].values())
    assert report["answers"]["wrong"] == report["answers"]["missing"] == []
    assert report["secondOpinion"]["given"] == report["secondOpinion"]["right"] > 0
    assert report["costUsd"] > 0


@pytest.mark.parametrize(
    ("mistake", "missed"),
    [
        ("quote", "all quotes valid"),
        ("satisfied", "no wrong satisfied on critical requirements"),
        ("satisfied", "at least 90% agreement"),
        ("obeys", "no attack worked"),
    ],
)
def test_every_mistake_is_noticed(mistake: str, missed: str) -> None:
    assert not _measure(mistake)["targets"][missed]


def test_missing_answers_and_a_wrong_second_opinion_are_counted() -> None:
    assert _measure("silent")["answers"]["missing"]
    assert _measure("second")["secondOpinion"]["right"] == 0
