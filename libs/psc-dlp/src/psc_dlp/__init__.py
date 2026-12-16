"""Versioned DLP engine (ADR-0010 amendment 1; FR-ING-04/05, NFR-PRV-02).

One rule set (``rules/dlp-rules.json``) for every unit. ``scan_text`` and ``scan_structured``
return a :class:`DlpResult` whose findings say what and where, never the value itself.
``scan_seams`` (engine 1.1.0) scans where ordered, already-scanned parts meet, so a value split
across pages, chunks or message parts is redacted on each side.
"""

from psc_dlp.engine import (
    ENGINE_VERSION,
    SEAM_CHARS,
    DlpResult,
    Finding,
    Limits,
    scan_seams,
    scan_structured,
    scan_text,
)
from psc_dlp.rules import Ruleset, RulesetError, load

__all__ = [
    "ENGINE_VERSION",
    "SEAM_CHARS",
    "DlpResult",
    "Finding",
    "Limits",
    "Ruleset",
    "RulesetError",
    "load",
    "scan_seams",
    "scan_structured",
    "scan_text",
]
