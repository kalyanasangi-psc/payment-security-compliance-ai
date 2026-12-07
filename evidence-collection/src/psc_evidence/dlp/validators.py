"""Validators that confirm a pattern match and narrow it to the span to act on.

Each validator receives the normalised text and the matched span and returns the confirmed spans
(normalised offsets). An empty list means "not this kind of data". Validators never return or log
the matched value.
"""

from __future__ import annotations

import base64
import binascii
import json
import math
import re
from collections import Counter
from collections.abc import Callable

Span = tuple[int, int]

_PAN_LENGTHS = range(13, 20)
# Major industry identifiers of the payment networks (2-series Mastercard, Amex/JCB/Diners, Visa,
# Mastercard, Discover/UnionPay/Maestro). A Luhn-valid number outside these is not treated as a PAN.
_PAN_FIRST_DIGITS = frozenset("23456")
_DIGIT_GROUP = re.compile(r"[0-9]{1,19}")


def luhn(digits: str) -> bool:
    if not digits.isdigit():
        return False
    total = 0
    for i, ch in enumerate(reversed(digits)):
        d = ord(ch) - 48
        if i % 2 == 1:
            d *= 2
            if d > 9:
                d -= 9
        total += d
    return total % 10 == 0


def is_pan(digits: str) -> bool:
    return len(digits) in _PAN_LENGTHS and digits[0] in _PAN_FIRST_DIGITS and luhn(digits)


def pan(text: str, span: Span) -> list[Span]:
    """The longest run of whole digit groups that is a PAN (groups are split by separators)."""
    start, end = span
    groups = [(m.start() + start, m.end() + start) for m in _DIGIT_GROUP.finditer(text[start:end])]
    best: Span | None = None
    best_len = 0
    for i in range(len(groups)):
        digits = ""
        for j in range(i, len(groups)):
            digits += text[groups[j][0] : groups[j][1]]
            if len(digits) > 19:
                break
            if len(digits) > best_len and is_pan(digits):
                best, best_len = (groups[i][0], groups[j][1]), len(digits)
    return [best] if best else []


def track_pan(text: str, span: Span) -> list[Span]:
    """Track data: the primary account number at its start must be a PAN."""
    match = re.search(r"[0-9]{13,19}", text[span[0] : span[1]])
    return [span] if match and is_pan(match.group()) else []


def _b64url(segment: str) -> bytes:
    return base64.urlsafe_b64decode(segment + "=" * (-len(segment) % 4))


def jwt(text: str, span: Span) -> list[Span]:
    header = text[span[0] : span[1]].split(".", 1)[0]
    try:
        decoded = json.loads(_b64url(header))
    except (ValueError, binascii.Error):
        return []
    return [span] if isinstance(decoded, dict) and "alg" in decoded else []


def shannon(value: str) -> float:
    counts = Counter(value)
    n = len(value)
    return -sum(c / n * math.log2(c / n) for c in counts.values())


def entropy(text: str, span: Span) -> list[Span]:
    """A secret-like value: long, mixed letters and digits, and close to random."""
    value = text[span[0] : span[1]]
    has_digit = any(c.isdigit() for c in value)
    mixed_case = any(c.isupper() for c in value) and any(c.islower() for c in value)
    return [span] if (has_digit or mixed_case) and shannon(value) >= 3.5 else []


def iso8583(text: str, span: Span) -> list[Span]:
    """MTI, primary (and secondary) bitmap with field 2 present, then a Luhn-valid PAN as LLVAR."""
    start = span[0]
    position = start + 4
    bitmap = text[position : position + 16]
    try:
        first = int(bitmap[0], 16)
    except (IndexError, ValueError):
        return []
    if not first & 0x4:  # field 2 (PAN) absent
        return []
    position += 16
    if first & 0x8:  # secondary bitmap present
        if not re.fullmatch(r"[0-9A-Fa-f]{16}", text[position : position + 16]):
            return []
        position += 16
    length_text = text[position : position + 2]
    if not length_text.isdigit():
        return []
    length = int(length_text)
    digits = text[position + 2 : position + 2 + length]
    if length not in _PAN_LENGTHS or len(digits) != length or not is_pan(digits):
        return []
    return [(start, position + 2 + length)]


# Tags whose presence makes a TLV payload prohibited: PAN (5A), track 2 equivalent (57), track 1
# equivalent (56), track data (9F6B, 9F1F, 9F20), PIN data (99) and the application cryptogram
# (9F26, named in ADR-0010).
_SENSITIVE_TAGS = frozenset({0x5A, 0x57, 0x56, 0x9F6B, 0x9F1F, 0x9F20, 0x99, 0x9F26})


def _tlv(data: bytes, depth: int = 0) -> tuple[int, set[int]] | None:
    """(element count, tags) if ``data`` is exactly a sequence of BER-TLV elements, else None."""
    if depth > 8:
        return None
    position, count, tags = 0, 0, set()
    while position < len(data):
        first = data[position]
        tag = first
        position += 1
        if first & 0x1F == 0x1F:
            for _ in range(3):
                if position >= len(data):
                    return None
                tag = (tag << 8) | data[position]
                position += 1
                if not data[position - 1] & 0x80:
                    break
            else:
                return None
        if position >= len(data):
            return None
        length = data[position]
        position += 1
        if length & 0x80:
            octets = length & 0x7F
            if octets not in (1, 2) or position + octets > len(data):
                return None
            length = int.from_bytes(data[position : position + octets], "big")
            position += octets
        if length == 0 or position + length > len(data):
            return None
        value = data[position : position + length]
        if first & 0x20:
            inner = _tlv(value, depth + 1)
            if inner is None:
                return None
            count += inner[0]
            tags |= inner[1]
        if tag == 0x5A and not _bcd_pan(value):
            return None
        tags.add(tag)
        count += 1
        position += length
    return count, tags


def _bcd_pan(value: bytes) -> bool:
    digits = value.hex().upper().rstrip("F")
    return digits.isdigit() and is_pan(digits)


def emv_tlv(text: str, span: Span) -> list[Span]:
    """A hex run that is BER-TLV with a sensitive tag, or that contains a PAN (5A) or track-2
    equivalent (57) element anywhere (padding, headers or other bytes around it)."""
    raw = text[span[0] : span[1]]
    hex_digits = raw.replace(" ", "")
    data = _hex_bytes(hex_digits)
    if data is None:
        return []
    parsed = _tlv(data)
    if parsed is not None:
        count, tags = parsed
        if count >= 2 and tags & _SENSITIVE_TAGS:
            return [span]
    if _embedded_card_element(data):
        return [span]
    shifted = _hex_bytes(hex_digits[1:])  # one stray leading hex digit shifts every byte
    return [span] if shifted is not None and _embedded_card_element(shifted) else []


def _hex_bytes(hex_digits: str) -> bytes | None:
    if len(hex_digits) % 2:
        hex_digits = hex_digits[:-1]
    try:
        return bytes.fromhex(hex_digits)
    except ValueError:
        return None


def _embedded_card_element(data: bytes) -> bool:
    """A 5A element with a valid PAN, or a 57 element starting with a valid PAN and a D separator,
    at any offset."""
    for i in range(len(data) - 8):
        tag, length = data[i], data[i + 1]
        value = data[i + 2 : i + 2 + length]
        if len(value) != length:
            continue
        if tag == 0x5A and 6 <= length <= 10 and _bcd_pan(value):
            return True
        if tag == 0x57 and 9 <= length <= 19:
            digits = value.hex().upper()
            pan_part = digits.split("D", 1)[0]
            if "D" in digits and pan_part.isdigit() and is_pan(pan_part):
                return True
    return False


VALIDATORS: dict[str, Callable[[str, Span], list[Span]]] = {
    "pan": pan,
    "track_pan": track_pan,
    "jwt": jwt,
    "entropy": entropy,
    "iso8583": iso8583,
    "emv_tlv": emv_tlv,
}
