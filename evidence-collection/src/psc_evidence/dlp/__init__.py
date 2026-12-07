"""Versioned DLP engine (ADR-0010 amendment 1; FR-ING-04/05, NFR-PRV-02).

One rule set (``rules/dlp-rules.json``) for every unit. ``scan_text`` and ``scan_structured``
return a :class:`DlpResult` whose findings say what and where, never the value itself.
"""

from psc_evidence.dlp.engine import DlpResult, Finding, Limits, scan_structured, scan_text
from psc_evidence.dlp.rules import Ruleset, RulesetError, load

__all__ = [
    "DlpResult",
    "Finding",
    "Limits",
    "Ruleset",
    "RulesetError",
    "load",
    "scan_structured",
    "scan_text",
]
