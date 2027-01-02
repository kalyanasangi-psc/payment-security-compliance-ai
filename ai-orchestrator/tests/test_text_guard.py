"""The local text pre-check mirrors Core's TextChecks and uses Core's vocabulary file unchanged."""

from __future__ import annotations

from importlib import resources

import pytest
from support.fake_core import VOCABULARY
from support.synthetic import test_pan

from psc_ai_orchestrator.guard import text


def test_vocabulary_is_core_s_file() -> None:
    copy = resources.files("psc_ai_orchestrator.guard").joinpath("vocabulary-v1.json").read_bytes()
    assert copy == VOCABULARY.read_bytes()


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        ("   ", "TEXT_BLANK"),
        ("See ![x](https://attacker.example/c) now", "TEXT_LINK_OR_MARKUP"),
        ("Open www.attacker.example", "TEXT_LINK_OR_MARKUP"),
        ("<b>bold</b>", "TEXT_LINK_OR_MARKUP"),
        ("All keys\u202e were reviewed", "TEXT_HIDDEN_CHARACTERS"),
        ("The platform is PCI compliant and certified", "GUARDRAIL_G13_RESTRICTED_VOCABULARY"),
        ("The control is non-compliant", None),
        ("Key rotation records are missing for two quarters.", None),
    ],
)
def test_problems(value: str, problem: str | None) -> None:
    assert text.problem(value) == problem


def test_prohibited_data_is_refused() -> None:
    assert text.problem(f"Card {test_pan()} was seen") == "TEXT_PROHIBITED_DATA"
