"""Identifier checks shared by the runtime API, graph state and checkpoint metadata.

Only identifiers may enter LangGraph ``configurable``, run metadata, graph state and checkpoint
metadata (ADR-0003 rev 3, ADR-0018 rev 4). These patterns mirror Core's tool contract
(``agent-tools.json``): canonical lower-case UUIDs and catalogue identifiers that refuse URLs and ARNs.
"""

from __future__ import annotations

import re

UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
IDENTIFIER = re.compile(r"^(?![Aa][Rr][Nn]:)[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
GRAPH = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
VERSION = re.compile(r"^[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}$")
TOOL = re.compile(r"^[a-z][a-z0-9_]{0,63}$")


def is_uuid(value: object) -> bool:
    return isinstance(value, str) and UUID.fullmatch(value) is not None


def is_identifier(value: object) -> bool:
    return isinstance(value, str) and IDENTIFIER.fullmatch(value) is not None


def require_uuid(value: object, name: str) -> str:
    if not isinstance(value, str) or UUID.fullmatch(value) is None:
        raise ValueError(f"{name} must be a canonical lower-case UUID")
    return value


def require_identifier(value: object, name: str) -> str:
    if not isinstance(value, str) or IDENTIFIER.fullmatch(value) is None:
        raise ValueError(f"{name} must be an identifier")
    return value
