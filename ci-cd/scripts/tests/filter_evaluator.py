"""Evaluates a CloudWatch Logs filter pattern for JSON events, as far as our filters use the syntax.

Follows AWS's description of filter patterns (read on 2026-12-27). It is ours, not AWS's: what it refuses to parse
may be valid there, and only a test account shows that AWS agrees.
"""

from __future__ import annotations

import re
from fnmatch import fnmatchcase
from typing import Any

TOKEN = re.compile(r'\s*(\(|\)|&&|\|\||!=|=|"[^"]*"|%[^%]*%|\$(?:\.\w+)+|NOT EXISTS|IS TRUE|IS FALSE)')
MISSING = object()


def _value(event: Any, path: str) -> Any:
    for part in path.split(".")[1:]:
        if not isinstance(event, dict) or part not in event:
            return MISSING
        event = event[part]
    return event


class _Parser:
    def __init__(self, pattern: str) -> None:
        if not (pattern.startswith("{ ") and pattern.endswith(" }")):
            raise ValueError("not a JSON filter")
        text, self.tokens, at = pattern[2:-2], [], 0
        while at < len(text):
            token = TOKEN.match(text, at)
            if not token:
                raise ValueError(f"cannot read {text[at : at + 30]!r}")
            self.tokens.append(token.group(1))
            at = token.end()

    def take(self, wanted: str | None = None) -> str:
        token = self.tokens.pop(0) if self.tokens else ""
        if not token or (wanted and token != wanted):
            raise ValueError(f"expected {wanted}, found {token!r}")
        return token

    def expression(self, event: Any) -> bool:
        result, word = self.term(event), None
        while self.tokens and self.tokens[0] in ("&&", "||"):
            # AWS gives && precedence; our filters never mix the two without parentheses.
            if word not in (None, self.tokens[0]):
                raise ValueError("&& and || mixed without parentheses")
            word = self.take()
            right = self.term(event)
            result = (result and right) if word == "&&" else (result or right)
        return result

    def term(self, event: Any) -> bool:
        if self.tokens and self.tokens[0] == "(":
            self.take("(")
            result = self.expression(event)
            self.take(")")
            return result
        value, operator = _value(event, self.take()), self.take()
        if operator == "NOT EXISTS":
            return value is MISSING
        if operator.startswith("IS "):
            return value is (operator == "IS TRUE")
        if operator not in ("=", "!="):
            raise ValueError(f"unknown operator {operator!r}")
        wanted = self.take()
        if not isinstance(value, str):
            return False
        if wanted[0] == "%":
            equal = re.search(wanted[1:-1], value) is not None
        else:
            equal = fnmatchcase(value, wanted[1:-1].replace("[", "[[]").replace("?", "[?]"))
        return equal if operator == "=" else not equal


def matches(pattern: str, event: dict[str, Any]) -> bool:
    parser = _Parser(pattern)
    result = parser.expression(event)
    if parser.tokens:
        raise ValueError("something follows the expression")
    return result
