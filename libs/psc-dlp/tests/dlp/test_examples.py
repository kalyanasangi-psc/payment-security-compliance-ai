"""The examples shared with Core: both programs must come to the same answer (FR-ING-04)."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from psc_dlp import scan_text

_FILE = json.loads((Path(__file__).parent / "examples.json").read_text(encoding="utf-8"))


def _filled(text: str) -> str:
    for name, parts in _FILE["values"].items():
        text = text.replace("{" + name + "}", "".join(parts))
    return text


@pytest.mark.parametrize("text", _FILE["prohibited"])
def test_prohibited(text: str) -> None:
    assert scan_text(_filled(text)).outcome != "clean"


@pytest.mark.parametrize("text", _FILE["harmless"])
def test_harmless(text: str) -> None:
    assert scan_text(_filled(text)).outcome == "clean"
