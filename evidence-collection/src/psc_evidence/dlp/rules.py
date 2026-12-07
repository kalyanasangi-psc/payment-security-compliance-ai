"""Loading and checking the versioned DLP rule set (ADR-0010 amendment 1).

The rule file ships inside this package and is the single definition used by every unit: this
engine applies every rule, Core log scrubbing applies the rules marked ``logScrub``.
"""

from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from functools import lru_cache
from importlib import resources
from typing import Any

SCHEMA = "psc-dlp-ruleset/1"
ACTIONS = frozenset({"redact", "reject"})
VALIDATORS = frozenset({"pan", "track_pan", "jwt", "entropy", "iso8583", "emv_tlv"})
CATEGORIES = frozenset(
    {
        "pan",
        "track_data",
        "cvv",
        "pin",
        "pin_block",
        "private_key",
        "secret_key",
        "cloud_credential",
        "token",
        "password",
        "secret",
        "iso8583",
        "emv_tlv",
    }
)
_SEMVER = re.compile(r"^[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}$")
# A group (or class) followed by an unbounded quantifier is refused: every repetition in the rule
# set must carry an upper bound, so matching stays linear in the input (no catastrophic
# backtracking). Single-character "+" and "*" are refused too.
_UNBOUNDED = re.compile(r"(?<!\\)(?:[+*]|\{[0-9]+,\})")


class RulesetError(ValueError):
    """The rule file is malformed; the engine refuses to run without a valid rule set."""


@dataclass(frozen=True, slots=True)
class Rule:
    id: str
    category: str
    action: str
    pattern: re.Pattern[str]
    # Capture groups to act on, first participating one wins; (0,) is the whole match.
    groups: tuple[int, ...]
    validator: str | None
    context: tuple[str, ...]
    context_window: int
    log_scrub: bool


@dataclass(frozen=True, slots=True)
class Ruleset:
    version: str
    digest: str
    rules: tuple[Rule, ...]


def _structure(pattern: str) -> str:
    """The pattern without escapes and character classes, so only quantifiers remain to check."""
    without_escapes = re.sub(r"\\.", "", pattern)
    return re.sub(r"\[[^\]]*\]", "", without_escapes)


def _text(value: object, message: str, max_length: int) -> str:
    if not isinstance(value, str) or not 0 < len(value) <= max_length:
        raise RulesetError(message)
    return value


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise RulesetError(message)


def _rule(raw: dict[str, Any]) -> Rule:
    allowed = {
        "id",
        "category",
        "action",
        "pattern",
        "group",
        "validator",
        "context",
        "contextWindow",
        "logScrub",
    }
    _require(isinstance(raw, dict) and set(raw) <= allowed, f"unexpected rule fields: {raw!r:.80}")
    rule_id = _text(raw.get("id"), "rule id", 64)
    _require(raw.get("category") in CATEGORIES, f"{rule_id}: category")
    _require(raw.get("action") in ACTIONS, f"{rule_id}: action")
    pattern = _text(raw.get("pattern"), f"{rule_id}: pattern", 1000)
    _require(not _UNBOUNDED.search(_structure(pattern)), f"{rule_id}: unbounded quantifier")
    try:
        # ASCII semantics, as in java.util.regex: the same file must mean the same in Core.
        compiled = re.compile(pattern, re.ASCII)
    except re.error as e:
        raise RulesetError(f"{rule_id}: pattern does not compile") from e
    raw_group = raw.get("group", 0)
    groups = tuple(raw_group) if isinstance(raw_group, list) else (raw_group,)
    _require(
        0 < len(groups) <= 5
        and all(isinstance(g, int) and not isinstance(g, bool) and 0 <= g <= compiled.groups for g in groups),
        f"{rule_id}: group",
    )
    validator = raw.get("validator")
    _require(validator is None or validator in VALIDATORS, f"{rule_id}: validator")
    raw_context = raw.get("context", [])
    _require(isinstance(raw_context, list), f"{rule_id}: context")
    context = [_text(c, f"{rule_id}: context", 64) for c in raw_context]
    window = raw.get("contextWindow", 0)
    _require(isinstance(window, int) and 0 <= window <= 2000, f"{rule_id}: contextWindow")
    _require(bool(context) == (window > 0), f"{rule_id}: context needs a window")
    log_scrub = raw.get("logScrub", False)
    _require(isinstance(log_scrub, bool), f"{rule_id}: logScrub")
    return Rule(
        id=rule_id,
        category=raw["category"],
        action=raw["action"],
        pattern=compiled,
        groups=groups,
        validator=validator,
        context=tuple(c.lower() for c in context),
        context_window=window,
        log_scrub=log_scrub,
    )


def canonical_digest(document: dict[str, Any]) -> str:
    """SHA-256 over canonical JSON (sorted keys, no whitespace, UTF-8)."""
    canonical = json.dumps(document, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def parse(document: dict[str, Any]) -> Ruleset:
    _require(isinstance(document, dict), "rule set must be an object")
    _require(document.get("schema") == SCHEMA, "schema")
    version = document.get("version")
    _require(isinstance(version, str) and bool(_SEMVER.match(version)), "version")
    raw_rules = document.get("rules")
    if not isinstance(raw_rules, list) or not 0 < len(raw_rules) <= 200:
        raise RulesetError("rules")
    rules = tuple(_rule(r) for r in raw_rules)
    _require(len({r.id for r in rules}) == len(rules), "duplicate rule id")
    return Ruleset(version=str(version), digest=canonical_digest(document), rules=rules)


@lru_cache(maxsize=1)
def load() -> Ruleset:
    """The packaged rule set. Raises :class:`RulesetError` if it is missing or malformed."""
    try:
        text = resources.files(__package__).joinpath("rules/dlp-rules.json").read_text("utf-8")
        document = json.loads(text)
    except (OSError, ValueError) as e:
        raise RulesetError("packaged DLP rule set cannot be read") from e
    return parse(document)
