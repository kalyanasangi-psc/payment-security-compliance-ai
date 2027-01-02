"""Pre-check of model text before it is proposed to Core (mirror of Core's ``TextChecks``).

Core refuses AI free text that is blank, that DLP would change, that holds links or markup
(exfiltration by rendering, ADR-0029) or restricted vocabulary (G13). Checking first lets the graph
fall back to a fixed platform text and an assessor review instead of losing the proposal. The
vocabulary file is a copy of Core's ``guardrails/vocabulary-v1.json``; a test keeps them equal.
"""

from __future__ import annotations

import json
import re
import unicodedata
from functools import cache
from importlib import resources

from psc_dlp import scan_text

LINK = re.compile(r"(?i)(\b(?:https?|ftp|file|data|javascript|vbscript|mailto)\s*:|\bwww\.|//[a-z0-9])")
MARKUP = re.compile(r"(<\s*[a-zA-Z/!?])|(!\[)|(\]\s*\()")


def _python_pattern(java: str) -> str:
    # Java's [\p{L}\p{N}] (a letter or digit) is [^\W_] in Python's Unicode-aware re.
    return java.replace(r"[\p{L}\p{N}]", r"[^\W_]")


@cache
def _restricted() -> tuple[re.Pattern[str], ...]:
    doc = json.loads(
        resources.files("psc_ai_orchestrator.guard").joinpath("vocabulary-v1.json").read_text("utf-8")
    )
    return tuple(re.compile(_python_pattern(p), re.IGNORECASE) for p in doc["restrictedPatterns"])


# As Core's ``VisibleText``: what has no shape of its own, besides the categories below.
_UNSEEN = re.compile(
    "[\u034f\u115f\u1160\u17b4\u17b5\u180b-\u180f\u2800\u3164\ufe00-\ufe0f\uffa0\U000e0100-\U000e01ef]"
)


def _hidden(text: str) -> bool:
    return _UNSEEN.search(text) is not None or any(
        unicodedata.category(c) in ("Cc", "Cf", "Cs", "Co", "Cn") and c not in "\n\r\t" for c in text
    )


def problem(text: str) -> str | None:
    """The first reason Core would refuse ``text``, or None."""
    if not text or not text.strip():
        return "TEXT_BLANK"
    result = scan_text(text)
    if result.outcome != "clean":
        return "TEXT_PROHIBITED_DATA"
    if _hidden(text):
        return "TEXT_HIDDEN_CHARACTERS"
    if LINK.search(text) or MARKUP.search(text):
        return "TEXT_LINK_OR_MARKUP"
    if any(p.search(text) for p in _restricted()):
        return "GUARDRAIL_G13_RESTRICTED_VOCABULARY"
    return None
