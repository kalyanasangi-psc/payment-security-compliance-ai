"""Looks for forbidden values in what the AI service stores, logs and traces.

Every value counts wherever it stands, with one exception. A number of up to eight digits (a PIN)
also occurs by chance in identifiers a machine generated: a run's state holds some 1,200 different
sequences of six digits, so one of four such PINs is found in about one of 200 runs. For these
values only, complete identifiers of four exact formats are left out of the text first. What
touches such an identifier, or is not exactly of its format, is searched like everything else. One
rare exception: digits directly behind a channel version whose random number is below 0.001 and
unusually short can make another valid one. In a decrypted state a separator prevents that.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime
from functools import cached_property

SHORT_DIGITS = 8  # longer values do not occur by chance

_NOT_BEFORE = r"(?<![0-9A-Za-z])"
_NOT_AFTER = r"(?![0-9A-Za-z])"
GENERATED = {
    # LangGraph's channel versions: a counter of 32 digits and a random number below one. In a
    # state each follows the digit of its own length ("3" of 0x33), so only what comes after is
    # checked. The random number has no fixed length: see ``_fraction``.
    "channel version": re.compile(r"0{24}[0-9]{8}\.([0-9]+(?:\.[0-9]+)?(?:e-[0-9]{2})?)" + _NOT_AFTER),
    # Also LangGraph's task ids, which are digests in this form. One without any letter is not
    # taken for one, here and below.
    "uuid": re.compile(
        _NOT_BEFORE
        + r"(?=[0-9-]{0,35}[a-f])[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        + _NOT_AFTER
    ),
    "time": re.compile(
        _NOT_BEFORE
        + r"(20[0-9]{2}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{6}\+00:00)"
        + _NOT_AFTER
    ),
    # Hexadecimal digests.
    "digest": re.compile(
        _NOT_BEFORE + r"(?=[0-9]*[a-f])(?:[0-9a-f]{64}|[0-9a-f]{40}|[0-9a-f]{32})" + _NOT_AFTER
    ),
}


def _fraction(text: str) -> bool:
    """Whether the checkpoint saver writes exactly this. Python writes a number with as few digits
    as tell it apart, 17 at most, so digits that touch it from behind make another text of it."""
    try:
        return 0 <= float(text) < 1 and f"{float(text):016}" == text
    except ValueError:
        return False


def _time(text: str) -> bool:
    try:
        datetime.fromisoformat(text)
    except ValueError:
        return False
    return True


_EXACT = {"channel version": _fraction, "time": _time}  # what a pattern alone cannot tell


def without_generated(text: str) -> str:
    for name, pattern in GENERATED.items():
        exact = _EXACT.get(name)

        def mark(
            found: re.Match[str], mark: str = f"<{name}>", exact: Callable[[str], bool] | None = exact
        ) -> str:
            return mark if exact is None or exact(found.group(1)) else found.group()

        text = pattern.sub(mark, text)
    return text


@dataclass(frozen=True)
class Forbidden:
    kind: str
    value: str = field(repr=False)

    @property
    def short_number(self) -> bool:
        return self.value.isascii() and self.value.isdigit() and len(self.value) <= SHORT_DIGITS


@dataclass(frozen=True)
class Sink:
    """One place that is searched. ``framed`` is the same text with a mark where bytes that are no
    text separate two values; without it, digits of neighbours would run together."""

    name: str
    text: str = field(repr=False)
    framed: str | None = field(default=None, repr=False)

    @cached_property
    def _for_short_numbers(self) -> str:
        return without_generated(self.text if self.framed is None else self.framed)

    def holds(self, forbidden: Forbidden) -> bool:
        if forbidden.short_number:
            return forbidden.value in self._for_short_numbers
        return forbidden.value in self.text


def finding(sink: str, forbidden: Forbidden) -> dict[str, object]:
    """What was found and where, without the value."""
    return {"sink": sink, "kind": forbidden.kind, "length": len(forbidden.value)}
