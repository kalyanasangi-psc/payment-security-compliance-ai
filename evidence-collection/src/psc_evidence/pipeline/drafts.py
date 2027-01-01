"""Drafts that people prepared on the platform are never evidence (FR-EVP-05).

Core refuses the very file of a draft by its checksum. Here a changed copy, or one saved in another
format, is recognised by the label it carries. Somebody who removes the label on purpose is not
(THREAT_MODEL.md, TM-83).
"""

from __future__ import annotations

import re

LABEL = "Draft \u2014 not evidence"  # as Core writes it (DraftFile.LABEL)

# Spaces of every kind, characters nobody sees (zero-width ones, joiners, the byte order mark) and the
# marks that make words bold or italic.
_GAP = r"[\s*_\u00ad\u200b-\u200f\u2060\ufeff]*"
# What editors and text extraction make of the dash.
_DASH = r"[-\u2010-\u2015\u2043\u2212\u2e3a\u2e3b\ufe58\ufe63\uff0d]"
_LABELLED = re.compile(rf"(?<![^\W_])draft{_GAP}(?:{_DASH}{_GAP})+not{_GAP}evidence(?![^\W_])", re.IGNORECASE)


def is_labelled(document: dict[str, object]) -> bool:
    """Whether a text of the parser's document holds the label, in whatever format it was sent."""
    waiting: list[object] = [document["units"]]
    while waiting:
        value = waiting.pop()
        if isinstance(value, str):
            if _LABELLED.search(value):
                return True
        elif isinstance(value, dict):
            waiting.extend(value.keys())
            waiting.extend(value.values())
        elif isinstance(value, list):
            waiting.extend(value)
    return False
