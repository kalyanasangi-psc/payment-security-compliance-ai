"""The DLP engine: scan, redact or reject (ADR-0010 amendment 1, FR-ING-04).

Results never carry a matched value, in any form (not even a hash: a PAN hash can be brute-forced).
Any internal error yields ``rejected``, never ``clean``.
"""

from __future__ import annotations

import bisect
import html
import logging
import re
import urllib.parse
from collections import Counter
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field, replace
from typing import Literal

from psc_dlp.normalise import normalise
from psc_dlp.rules import CATEGORIES, Rule, Ruleset, load
from psc_dlp.validators import VALIDATORS, Span

Outcome = Literal["clean", "redacted", "rejected"]
OUT_OF_MEMORY = "out of memory"
_LOG = logging.getLogger(__name__)
_MAX_PASSES = 3
# The engine's own version (the rule set is versioned separately). 1.1.0 (increment 1.5d): seam
# scanning across ordered parts (``scan_seams``) and the CSV row pass in ``scan_structured``.
ENGINE_VERSION = "1.2.0"
# Characters taken from each side of a seam: longer than the longest PAN the rule set accepts
# (19 digits with up to 4 separators between each, 19 + 18 * 4 = 91 characters).
SEAM_CHARS = 96


@dataclass(frozen=True, slots=True)
class Limits:
    max_chars: int = 5_000_000
    max_findings: int = 10_000
    max_depth: int = 32
    max_leaves: int = 1_000_000


@dataclass(frozen=True, slots=True)
class Finding:
    """Where a prohibited item was found. Never the item itself."""

    rule_id: str
    category: str
    action: str
    start: int
    end: int
    path: str = ""


@dataclass(frozen=True, slots=True)
class DlpResult:
    outcome: Outcome
    ruleset_version: str
    ruleset_digest: str
    findings: tuple[Finding, ...] = ()
    reason: str | None = None
    # The redacted content for ``redacted``, the original for ``clean``, None for ``rejected``.
    content: object = field(default=None, repr=False)

    @property
    def categories(self) -> tuple[str, ...]:
        return tuple(sorted({f.category for f in self.findings}))


def _context_ok(rule: Rule, lowered: str, span: Span) -> bool:
    if not rule.context:
        return True
    start = max(0, span[0] - rule.context_window)
    window = lowered[start : span[1] + rule.context_window]
    return any(keyword in window for keyword in rule.context)


def _find(text: str, ruleset: Ruleset, limits: Limits) -> list[Finding]:
    normalised = normalise(text)
    target = normalised.text
    lowered = target.lower()
    findings: list[Finding] = []
    for rule in ruleset.rules:
        validator = VALIDATORS[rule.validator] if rule.validator else None
        position = 0
        while position <= len(target):
            match = rule.pattern.search(target, position)
            if match is None:
                break
            spans: list[Span] = [match.span()]
            if validator is not None:
                spans = validator(target, match.span())
            if not spans:
                position = _resume(rule, match)
                continue
            # Continue after the confirmed value, not the whole candidate: a second value may
            # start inside the candidate (two PANs side by side).
            position = max(match.start() + 1, max(end for _, end in spans))
            for span in spans:
                if not _context_ok(rule, lowered, span):
                    continue
                act = _act_span(rule, match, span)
                if act is None:
                    continue
                if rule.validator not in _NUMBERS:
                    if act[1] >= match.end():  # else the rule itself saw the end, such as a quote
                        act = _secret_span(target, act)
                    # A value can hold the label of the next one: "password=a&x=password=...".
                    position = max(match.start() + 1, act[0])
                start, end = normalised.span(*act)
                findings.append(Finding(rule.id, rule.category, rule.action, start, end))
                if len(findings) > limits.max_findings:
                    raise _TooManyError
    return _outside_markers(text, findings)


# Validators whose candidate may hide a real value starting inside it (a PAN after an unrelated
# number group): a rejected candidate resumes one character later. The TLV validator already
# checks every offset of its run, so it resumes near the end, overlapping by one element.
_RETRY_INSIDE = frozenset({"pan", "track_pan", "iso8583"})
_TLV_OVERLAP = 96  # longer than the longest spaced 57 element (21 bytes, 63 characters)


def _resume(rule: Rule, match: re.Match[str]) -> int:
    if rule.validator in _RETRY_INSIDE:
        return match.start() + 1
    if rule.validator == "emv_tlv":
        return max(match.start() + 1, match.end() - _TLV_OVERLAP)
    return max(match.end(), match.start() + 1)


def _act_span(rule: Rule, match: re.Match[str], validated: Span) -> Span | None:
    """The span to act on: the first participating capture group, or the validated span."""
    for group in rule.groups:
        if group == 0:
            return validated if validated[0] < validated[1] else None
        if match.start(group) >= 0 and match.start(group) < match.end(group):
            return match.start(group), match.end(group)
    return None


_CONTROL = re.compile(r"[\x00-\x08\x0e-\x1f\x7f-\x84\x86-\x9f]")


# The patterns have a longest length. Where a secret at least this long goes on behind it, nobody knows its
# end: the rest of the line goes, too. At a sign that ends a secret, such as a comma, it is complete.
_LONG_SECRET = 128
_SECRET_ENDS = frozenset(" \t\r\n\"',;&<>()[]{}")
_NUMBERS = frozenset({"pan", "track_pan", "iso8583", "emv_tlv"})


_ESCAPE = re.compile(r"%[0-9A-Fa-f]{2}")


def _secret_span(text: str, span: Span) -> Span:
    start, end = span
    if _ESCAPE.match(text, end):  # the secret goes on in URL escapes, which its pattern does not know
        while end < len(text) and text[end] not in _SECRET_ENDS:
            end += 1
    if end - start < _LONG_SECRET or end == len(text) or text[end] in _SECRET_ENDS:
        return start, end
    line = text.find("\n", end)
    return start, len(text) if line < 0 else line


def _decoded(text: str) -> str | None:
    """The text with URL escapes and HTML character references decoded, if that changes it."""
    if not any(sign in text for sign in "%&+"):
        return None
    decoded = text
    for _ in range(3):  # nested encodings (%2520, &#37;34) up to three layers
        step = html.unescape(urllib.parse.unquote_plus(decoded))
        if step == decoded:
            break
        decoded = step
    decoded = _CONTROL.sub("", decoded)  # what an escape stands for can be invisible
    return decoded if decoded != text else None


def _encoded_only(text: str, plain: list[Finding], ruleset: Ruleset, limits: Limits) -> list[Finding]:
    """Findings that only decoding reveals (offsets refer to the decoded text, path "<decoded>")."""
    decoded = _decoded(text)
    if decoded is None:
        return []
    found = _find(decoded, ruleset, limits)
    shown = Counter(f.category for f in plain)
    revealed = Counter(f.category for f in found)
    if not any(count > shown[category] for category, count in revealed.items()):
        return []
    return [Finding(f.rule_id, f.category, f.action, f.start, f.end, "<decoded>") for f in found]


class _TooManyError(Exception):
    pass


# Only exact category names: a marker-shaped wrapper around anything else is still scanned.
_MARKER = re.compile(r"\[REDACTED:(?:" + "|".join(sorted(CATEGORIES)) + r")\]")


def _outside_markers(text: str, findings: list[Finding]) -> list[Finding]:
    """Findings on redacted text, without those that lie entirely inside a redaction marker."""
    markers = [m.span() for m in _MARKER.finditer(text)]
    return [f for f in findings if not any(s <= f.start and f.end <= e for s, e in markers)]


def _redact(text: str, findings: list[Finding]) -> str:
    merged: list[tuple[int, int, str]] = []
    for start, end, category in sorted((f.start, f.end, f.category) for f in findings):
        if merged and start <= merged[-1][1]:
            last_start, last_end, last_category = merged[-1]
            merged[-1] = (last_start, max(last_end, end), last_category)
            continue
        merged.append((start, end, category))
    out: list[str] = []
    position = 0
    for start, end, category in merged:
        out.append(text[position:start])
        out.append(f"[REDACTED:{category}]")
        position = end
    out.append(text[position:])
    return "".join(out)


def _rejected(ruleset: Ruleset, reason: str, findings: Sequence[Finding] = ()) -> DlpResult:
    return DlpResult("rejected", ruleset.version, ruleset.digest, tuple(findings), reason, None)


def scan_text(text: str, *, limits: Limits | None = None, ruleset: Ruleset | None = None) -> DlpResult:
    """Scan one text unit. ``redacted`` results carry the redacted text in ``content``."""
    rules = ruleset or load()
    bounds = limits or Limits()
    try:
        if not isinstance(text, str):
            return _rejected(rules, "not text")
        if len(text) > bounds.max_chars:
            return _rejected(rules, "too large")
        findings = _find(text, rules, bounds)
        if any(f.action == "reject" for f in findings):
            return _rejected(rules, "prohibited content", findings)
        encoded = _encoded_only(text, findings, rules, bounds)
        if encoded:
            # Encoded values cannot be redacted in place; the unit is rejected (fail closed).
            return _rejected(rules, "prohibited content in encoded form", findings + encoded)
        if not findings:
            return DlpResult("clean", rules.version, rules.digest, (), None, text)
        redacted = text
        current = findings
        for _ in range(_MAX_PASSES):
            redacted = _redact(redacted, current)
            current = _find(redacted, rules, bounds)
            if not current:
                return DlpResult("redacted", rules.version, rules.digest, tuple(findings), None, redacted)
            if any(f.action == "reject" for f in current):
                return _rejected(rules, "prohibited content", findings + current)
        return _rejected(rules, "redaction did not converge", findings)
    except _TooManyError:
        return _rejected(rules, "too many findings")
    except MemoryError:
        return _rejected(rules, OUT_OF_MEMORY)  # says nothing about the content; the caller may tell it apart
    except Exception:  # noqa: BLE001 - fail closed on any engine error, without logging content
        _LOG.error("DLP scan failed; content rejected (ruleset %s)", rules.version)
        return _rejected(rules, "engine error")


# ---------- Seams: a value split across ordered parts (increment 1.5d) ----------


class _Joined:
    """Ordered parts read as one text, ``separator`` between neighbours, never materialised."""

    def __init__(self, parts: Sequence[str], separator: str) -> None:
        self.parts = parts
        self.separator = separator
        self.starts: list[int] = []
        self.ends: list[int] = []  # end of each part plus the separator after it
        position = 0
        for part in parts:
            self.starts.append(position)
            position += len(part) + len(separator)
            self.ends.append(position)
        self.length = max(0, position - len(separator))

    def index(self, position: int) -> int:
        """The part whose segment (part and following separator) holds ``position``."""
        return bisect.bisect_right(self.ends, position)

    def char(self, position: int) -> str:
        i = self.index(position)
        offset = position - self.starts[i]
        part = self.parts[i]
        return part[offset] if offset < len(part) else self.separator[offset - len(part)]

    def slice(self, start: int, end: int) -> str:
        out: list[str] = []
        position = start
        i = self.index(start) if start < end else 0
        while position < end:
            part, base = self.parts[i], self.starts[i]
            stop = min(end, self.ends[i])
            a, b = position - base, stop - base
            if a < len(part):
                out.append(part[a : min(b, len(part))])
            if b > len(part):
                out.append(self.separator[max(a - len(part), 0) : b - len(part)])
            position = stop
            i += 1
        return "".join(out)

    def touched(self, start: int, end: int) -> list[tuple[int, int, int]]:
        """(part, start, end) in part offsets for every part the span [start, end) covers."""
        out: list[tuple[int, int, int]] = []
        i = self.index(start)
        while i < len(self.parts) and self.starts[i] < end:
            base = self.starts[i]
            a, b = max(start, base), min(end, base + len(self.parts[i]))
            if a < b:
                out.append((i, a - base, b - base))
            i += 1
        return out


def _trim_digits(joined: _Joined, start: int, end: int, seam: int, seam_end: int) -> tuple[int, int]:
    """A window that never starts or ends inside a digit run: a cut run would let a part of a
    longer number pass the PAN rule's lookarounds (a match the whole text does not have)."""
    digit = joined.char
    while 0 < start < seam and digit(start - 1).isdecimal() and digit(start).isdecimal():
        start += 1
    while seam_end < end < joined.length and digit(end).isdecimal() and digit(end - 1).isdecimal():
        end -= 1
    return start, end


class _Sides:
    """Each part's share of one seam window, scanned alone (cached): what the part shows itself."""

    def __init__(self, joined: _Joined, start: int, end: int, ruleset: Ruleset, limits: Limits) -> None:
        self._joined, self._start, self._end = joined, start, end
        self._ruleset, self._limits = ruleset, limits
        self._cache: dict[int, tuple[str, list[Finding]]] = {}

    def _side(self, part: int) -> tuple[str, list[Finding]]:
        if part not in self._cache:
            base = self._joined.starts[part]
            a = max(self._start, base)
            b = min(self._end, base + len(self._joined.parts[part]))
            text = self._joined.slice(a, b)
            shift = a - self._start  # side offsets -> window offsets
            found = _find(text, self._ruleset, self._limits)
            self._cache[part] = (text, [replace(f, start=f.start + shift, end=f.end + shift) for f in found])
        return self._cache[part]

    def findings(self, part: int) -> list[Finding]:
        return self._side(part)[1]

    def encoded(self, part: int) -> bool:
        text, found = self._side(part)
        return bool(_encoded_only(text, found, self._ruleset, self._limits))


def _seam_findings(joined: _Joined, ruleset: Ruleset, limits: Limits) -> list[tuple[str, str, str, int, int]]:
    """Findings (rule, category, action, start, end in joined offsets) that only the joined text
    shows: those crossing a seam, and those inside one part that its window side alone does not
    show (context from across the seam). Raises :class:`_RejectError` for encoded values."""
    found: dict[tuple[str, int, int], tuple[str, str, str, int, int]] = {}
    windows: set[tuple[int, int]] = set()
    for i in range(len(joined.parts) - 1):
        seam = joined.starts[i] + len(joined.parts[i])
        seam_end = seam + len(joined.separator)
        start, end = max(0, seam - SEAM_CHARS), min(joined.length, seam_end + SEAM_CHARS)
        start, end = _trim_digits(joined, start, end, seam, seam_end)
        if (start, end) in windows:
            continue
        windows.add((start, end))
        window = joined.slice(start, end)
        plain = _find(window, ruleset, limits)
        sides = _Sides(joined, start, end, ruleset, limits)
        for f in plain:
            parts = joined.touched(start + f.start, start + f.end)
            if not parts:
                continue
            own = (f.rule_id, f.start, f.end)
            alone = sides.findings(parts[0][0]) if len(parts) == 1 else []
            if any((g.rule_id, g.start, g.end) == own for g in alone):
                continue  # the part alone shows it: the per-part scan covers it
            key = (f.rule_id, start + f.start, start + f.end)
            found.setdefault(key, (f.rule_id, f.category, f.action, start + f.start, start + f.end))
            if len(found) > limits.max_findings:
                raise _TooManyError
        if _encoded_only(window, plain, ruleset, limits):
            touched = {p for p, _, _ in joined.touched(start, end)}
            if not any(sides.encoded(p) for p in touched):
                raise _RejectError("prohibited content in encoded form")
    return sorted(found.values(), key=lambda f: (f[3], f[4], f[0]))


def _seam_pass(
    parts: Sequence[str], separator: str, ruleset: Ruleset, limits: Limits
) -> tuple[list[str], list[Finding]]:
    """The parts with every seam finding redacted on each side, and the findings (per part,
    ``path`` "[i]"). Raises :class:`_RejectError` (with the findings so far) if one rejects."""
    current = list(parts)
    findings: list[Finding] = []
    for _ in range(_MAX_PASSES):
        joined = _Joined(current, separator)
        new: list[Finding] = []
        for rule_id, category, action, start, end in _seam_findings(joined, ruleset, limits):
            for part, a, b in joined.touched(start, end):
                new.append(Finding(rule_id, category, action, a, b, f"[{part}]"))
        if not new:
            return current, findings
        findings.extend(new)
        if any(f.action == "reject" for f in new):
            raise _RejectError("prohibited content", findings)
        if len(findings) > limits.max_findings:
            raise _RejectError("too many findings", findings)
        by_part: dict[int, list[Finding]] = {}
        for f in new:
            by_part.setdefault(int(f.path[1:-1]), []).append(f)
        for part, spans in by_part.items():
            current[part] = _redact(current[part], spans)
    raise _RejectError("redaction did not converge", findings)


def scan_seams(
    parts: Sequence[str],
    *,
    separator: str = "\n",
    limits: Limits | None = None,
    ruleset: Ruleset | None = None,
) -> DlpResult:
    """Scan where ordered parts meet (pages, chunks, cells, message parts), after each part was
    scanned on its own. Each seam is read as the last ``SEAM_CHARS`` characters before it, the
    separator and the first ``SEAM_CHARS`` after it (spanning short parts); a value that crosses
    it is redacted on each side, with the same marker as ``scan_text``. Values wholly inside one
    part are left to the per-part scan, unless they show only with context from across the seam.
    A crossing value whose rule rejects rejects the whole input. ``content`` is the tuple of
    parts (redacted for ``redacted``); findings use part offsets with ``path`` "[i]"."""
    rules = ruleset or load()
    bounds = limits or Limits()
    try:
        if not isinstance(parts, (list, tuple)) or not all(isinstance(p, str) for p in parts):
            return _rejected(rules, "not text")
        if not isinstance(separator, str) or len(separator) > 4:
            return _rejected(rules, "not text")
        content, findings = _seam_pass(parts, separator, rules, bounds)
    except _RejectError as e:
        return _rejected(rules, e.reason, e.findings)
    except _TooManyError:
        return _rejected(rules, "too many findings")
    except MemoryError:
        return _rejected(rules, OUT_OF_MEMORY)  # says nothing about the content; the caller may tell it apart
    except Exception:  # noqa: BLE001 - fail closed on any engine error, without logging content
        _LOG.error("DLP seam scan failed; content rejected (ruleset %s)", rules.version)
        return _rejected(rules, "engine error")
    if not findings:
        return DlpResult("clean", rules.version, rules.digest, (), None, tuple(parts))
    return DlpResult("redacted", rules.version, rules.digest, tuple(findings), None, tuple(content))


def _join(path: str, key: object) -> str:
    return f"{path}[{key}]" if isinstance(key, int) else f"{path}.{key}" if path else str(key)


def scan_structured(
    value: object, *, limits: Limits | None = None, ruleset: Ruleset | None = None
) -> DlpResult:
    """Scan parsed JSON, CSV rows or XML-as-dict. Keys give context ("password: ..."); each leaf
    is scanned as ``key: value``, where the key includes its parent's name and, for CSV rows, the
    column header; only the value part is redacted. Keys and headers are scanned as text."""
    rules = ruleset or load()
    bounds = limits or Limits()
    findings: list[Finding] = []
    leaves = 0

    def visit(node: object, key: str, path: str, depth: int) -> object:
        nonlocal leaves
        if depth > bounds.max_depth:
            raise _RejectError("too deep")
        if isinstance(node, Mapping):
            out: dict[str, object] = {}
            for k, v in node.items():
                name = str(k)
                key_result = scan_text(name, limits=bounds, ruleset=rules)
                if key_result.outcome != "clean":
                    findings.extend(_at(key_result.findings, _join(path, "<key>")))
                    if key_result.outcome == "rejected":
                        raise _RejectError("prohibited content")
                    name = str(key_result.content)
                out[name] = visit(v, _context(key, str(k)), _join(path, name), depth + 1)
            return out
        if isinstance(node, (list, tuple)):
            header = _csv_header(node)
            if header is not None:
                rows: list[object] = [visit(list(node[0]), key, _join(path, 0), depth + 1)]
                for i, row in enumerate(node[1:], start=1):
                    if depth + 1 > bounds.max_depth:
                        raise _RejectError("too deep")
                    cells = list(row) if isinstance(row, (list, tuple)) else [row]
                    cleaned = [
                        visit(
                            cell,
                            _context(key, header[c] if c < len(header) else ""),
                            _join(_join(path, i), c),
                            depth + 2,
                        )
                        for c, cell in enumerate(cells)
                    ]
                    rows.append(row_pass(cleaned, _join(path, i)))
                return rows
            return [visit(v, key, _join(path, i), depth + 1) for i, v in enumerate(node)]
        if node is None or isinstance(node, bool):
            return node
        leaves += 1
        if leaves > bounds.max_leaves:
            raise _RejectError("too many values")
        text = str(node)
        prefix = f"{key}: " if key else ""
        result = scan_text(prefix + text, limits=bounds, ruleset=rules)
        if result.outcome == "clean":
            return node
        findings.extend(_at(result.findings, path, len(prefix)))
        if len(findings) > bounds.max_findings:
            raise _RejectError("too many findings")
        if result.outcome == "rejected":
            raise _RejectError(result.reason or "prohibited content")
        redacted = str(result.content)
        if not redacted.startswith(prefix):  # the key text itself was redacted: drop the value
            return "[REDACTED]"
        return redacted[len(prefix) :]

    def row_pass(cells: list[object], path: str) -> list[object]:
        """Adjacent cells of one CSV row read as one line (single spaces): a value split across
        cells is redacted in each cell it touches. Mappings, lists, None and booleans end a run."""
        out = list(cells)
        run: list[int] = []
        for c in [*range(len(cells)), -1]:
            cell = cells[c] if c >= 0 else None
            if c >= 0 and not (cell is None or isinstance(cell, (bool, Mapping, list, tuple))):
                run.append(c)
                continue
            if len(run) > 1:
                try:
                    parts, found = _seam_pass([str(cells[r]) for r in run], " ", rules, bounds)
                except _RejectError as e:
                    findings.extend(_cells(e.findings, run, path))
                    raise
                findings.extend(_cells(found, run, path))
                if len(findings) > bounds.max_findings:
                    raise _RejectError("too many findings")
                for r, text in zip(run, parts, strict=True):
                    if text != str(cells[r]):
                        out[r] = text
            run = []
        return out

    try:
        content = visit(value, "", "", 0)
    except _TooManyError:
        return _rejected(rules, "too many findings", findings)
    except _RejectError as e:
        return _rejected(rules, e.reason, findings)
    except MemoryError:
        return _rejected(rules, OUT_OF_MEMORY)  # says nothing about the content; the caller may tell it apart
    except Exception:  # noqa: BLE001 - fail closed
        _LOG.error("DLP structured scan failed; content rejected (ruleset %s)", rules.version)
        return _rejected(rules, "engine error")
    if not findings:
        return DlpResult("clean", rules.version, rules.digest, (), None, value)
    return DlpResult("redacted", rules.version, rules.digest, tuple(findings), None, content)


_NON_WORD = re.compile(r"[^A-Za-z0-9]{1,64}")
_CONTEXT_MAX = 120


def _context(parent: str, key: str) -> str:
    """The key a leaf is scanned with: its own name, joined to its parent's for nested values
    ({"cvv": {"value": "123"}} is scanned as "cvv_value: 123"). Spaces and punctuation become "_",
    so headers such as "CVV Code" or "Password (temp)" read as identifiers."""
    joined = _NON_WORD.sub("_", f"{parent}_{key}" if parent and key else parent or key).strip("_")
    if len(joined) <= _CONTEXT_MAX:
        return joined
    # Keep the innermost segments that fit, cut at a "_" boundary (the rules' identifier prefix
    # allows 128 characters before the keyword).
    tail = joined[-_CONTEXT_MAX:]
    cut = tail.find("_")
    return tail[cut + 1 :] if 0 <= cut < len(tail) - 1 else tail


def _csv_header(node: Sequence[object]) -> list[str] | None:
    """The header of CSV-like rows (a list of lists whose first row is all text), else None."""
    if len(node) < 2 or not all(isinstance(row, (list, tuple)) for row in node):
        return None
    first = node[0]
    if not isinstance(first, (list, tuple)) or not all(isinstance(cell, str) for cell in first):
        return None
    return [str(cell) for cell in first]


class _RejectError(Exception):
    def __init__(self, reason: str, findings: Sequence[Finding] = ()) -> None:
        super().__init__(reason)
        self.reason = reason
        self.findings = tuple(findings)


def _cells(findings: Sequence[Finding], run: Sequence[int], path: str) -> list[Finding]:
    """Seam findings ("[k]", the k-th cell of a run) at the cells' own paths."""
    return [replace(f, path=_join(path, run[int(f.path[1:-1])])) for f in findings]


def _at(findings: Sequence[Finding], path: str, offset: int = 0) -> list[Finding]:
    return [
        Finding(f.rule_id, f.category, f.action, max(0, f.start - offset), max(0, f.end - offset), path)
        for f in findings
    ]
