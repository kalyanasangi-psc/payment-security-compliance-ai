"""Drafts that people prepared on the platform are never evidence (FR-EVP-05).

Core refuses the very file of a draft by its checksum. Here a changed copy, or one saved in another
format, is recognised by the label it carries. Somebody who removes the label on purpose is not
(THREAT_MODEL.md, TM-83).
"""

from __future__ import annotations

import re
from collections.abc import Iterator

LABEL = "Draft \u2014 not evidence"  # as Core writes it (DraftFile.LABEL)

# Spaces of every kind, characters nobody sees (zero-width ones, joiners, the byte order mark) and the
# marks that make words bold or italic.
_GAP = r"[\s*_\u00ad\u200b-\u200f\u2060\ufeff]*"
# What editors and text extraction make of the dash.
_DASH = r"[-\u2010-\u2015\u2043\u2212\u2e3a\u2e3b\ufe58\ufe63\uff0d]"
_LABELLED = re.compile(rf"(?<![^\W_])draft{_GAP}(?:{_DASH}{_GAP})+not{_GAP}evidence(?![^\W_])", re.IGNORECASE)


def is_labelled(document: dict[str, object]) -> bool:
    """Whether the parser's document holds the label, in whatever format it was sent.

    The texts are read one after the other as they stand in the document, so a label that is spread over
    neighbouring cells, fields or pages is found as well.
    """
    units = document["units"]
    contents = [u["content"] for u in units if isinstance(u, dict)] if isinstance(units, list) else []
    readings = (_texts(contents), _texts(contents, names=False), _texts(units))
    return any(_LABELLED.search("\n".join(reading)) for reading in readings)


def _texts(document: object, *, names: bool = True) -> Iterator[str]:
    """All texts in the order of the document, with or without the names of fields."""
    waiting = [document]
    while waiting:
        value = waiting.pop()
        if isinstance(value, str):
            yield value
        elif isinstance(value, dict):
            waiting.extend(part for k, v in reversed(value.items()) for part in ((v, k) if names else (v,)))
        elif isinstance(value, list):
            waiting.extend(reversed(value))
