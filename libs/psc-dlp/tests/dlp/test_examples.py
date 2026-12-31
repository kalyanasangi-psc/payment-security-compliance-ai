"""The examples shared with Core: both programs must come to the same answer (FR-ING-04)."""

from __future__ import annotations

import html.entities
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


def test_core_knows_the_same_character_names() -> None:
    names = Path(__file__).parents[4] / "backend/src/main/resources/dlp/character-names.txt"
    lines = [line.split() for line in names.read_text().splitlines() if not line.startswith("#")]
    assert {name: "".join(chr(int(c, 16)) for c in codes) for name, *codes in lines} == html.entities.html5


def test_a_very_long_password_goes_as_a_whole() -> None:
    found = scan_text("db password=" + "Ab1x" * 150 + " end\nnext line")
    assert found.content == "db password=[REDACTED:password]\nnext line"


@pytest.mark.parametrize("size", [100, 130, 300])
def test_the_secret_after_a_long_one_goes_too(size: int) -> None:
    found = scan_text("password=" + "a" * size + ",password= " + "Zx9w" * 3)
    assert "Zx9w" not in str(found.content) and "aa" not in str(found.content)


@pytest.mark.parametrize(
    "form", ['password="{}"', "password='{}'", "<password>{}</password>", "ftp://u:{}@h"]
)
def test_long_quoted_secrets_are_found(form: str) -> None:
    found = scan_text("x " + form.format("Hj5k" * 200) + " y")
    assert found.outcome == "redacted" and "Hj5k" not in str(found.content)


def test_a_token_that_goes_on_in_escapes_goes_as_a_whole() -> None:
    found = scan_text("Bearer Ab3dEf6hIj9kLm2nOp%2Fq5Rs8Tu%3D end")
    assert found.content == "Bearer [REDACTED:token] end"


def test_a_label_inside_a_value_still_counts() -> None:
    found = scan_text('password=Qw7rTz&x=password="Vn4x Bm5y" end')
    assert "Vn4x" not in str(found.content) and "Bm5y" not in str(found.content)


def test_what_follows_a_complete_long_secret_stays() -> None:
    found = scan_text("ftp://u:" + "Hj5k" * 50 + "@host.example/path and more")
    assert found.content == "ftp://u:[REDACTED:password]@host.example/path and more"
