"""Strict JSON: duplicate keys, NaN and trailing data are refused (mirrors Core's strict parser)."""

from __future__ import annotations

import json
from typing import Any


class StrictJsonError(ValueError):
    """The text is not strict JSON."""


def _pairs(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for key, value in pairs:
        if key in out:
            raise StrictJsonError("duplicate key")
        out[key] = value
    return out


def _constant(name: str) -> Any:
    raise StrictJsonError("non-finite number")


def loads(data: str | bytes) -> Any:
    try:
        text = data.decode("utf-8") if isinstance(data, bytes) else data
        return json.loads(text, object_pairs_hook=_pairs, parse_constant=_constant)
    except StrictJsonError:
        raise
    except (ValueError, UnicodeDecodeError) as e:
        raise StrictJsonError("not JSON") from e


def dumps(value: Any) -> bytes:
    return json.dumps(value, separators=(",", ":"), allow_nan=False, ensure_ascii=False).encode("utf-8")
