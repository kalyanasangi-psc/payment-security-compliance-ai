"""Normalisation before matching, with a map back to original offsets.

Folds compatibility forms (NFKC: fullwidth digits and letters), maps every Unicode decimal digit
to ASCII, dash to "-" and space to " ", and drops characters that only hide or split a value
(format controls such as zero-width and bidi characters, combining marks, soft hyphen). Every
character of the normalised text keeps the index of the original character it came from, so
findings and redactions apply to the original text.
"""

from __future__ import annotations

import unicodedata
from array import array
from dataclasses import dataclass

_INVISIBLE = frozenset({"​", "‌", "‍", "⁠", "﻿", "­", "᠎"})


@dataclass(frozen=True, slots=True)
class Normalised:
    text: str
    origin: array[int]

    def span(self, start: int, end: int) -> tuple[int, int]:
        """Original [start, end) covering normalised [start, end)."""
        return self.origin[start], self.origin[end - 1] + 1


def normalise(text: str) -> Normalised:
    out: list[str] = []
    origin = array("q")
    for index, ch in enumerate(text):
        if ch.isascii():
            out.append(" " if ch in "\f\v" else ch)
            origin.append(index)
            continue
        for folded in unicodedata.normalize("NFKC", ch):
            mapped = _fold(folded)
            if mapped:
                out.append(mapped)
                origin.append(index)
    return Normalised("".join(out), origin)


def _fold(ch: str) -> str:
    """One normalised character, or "" for characters that only hide or split a value."""
    if ch.isascii():
        return ch
    category = unicodedata.category(ch)
    if ch in _INVISIBLE or category in ("Cf", "Mn", "Me"):
        return ""  # format controls (bidi, zero-width, word joiner), combining marks
    if category == "Nd":
        return str(unicodedata.digit(ch))
    if category == "Pd":
        return "-"  # en dash, em dash, hyphen variants
    if category in ("Zs", "Zl", "Zp") or ch == "\x85":
        return " "  # spaces, line and paragraph separators, next line
    return ch
