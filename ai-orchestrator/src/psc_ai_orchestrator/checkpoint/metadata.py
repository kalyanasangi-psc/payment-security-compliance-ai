"""Checkpoint metadata may hold identifiers only (ADR-0003 rev 3, ADR-0018 rev 4).

Savers store metadata as plain JSON outside the encrypting serializer, and LangGraph copies string
and number values from ``configurable`` and run ``metadata`` into it. Anything that is not on this
allowlist, or whose value is not an identifier, is refused before it is written.
"""

from __future__ import annotations

import re
from collections.abc import Mapping

from psc_ai_orchestrator import ids

_TOKENISH = re.compile(r"^[A-Za-z0-9._:-]{0,128}$")
_SOURCES = frozenset({"input", "loop", "update", "fork"})


class MetadataNotIdentifiersError(ValueError):
    """Metadata holds something other than identifiers (the message names the key, not the value)."""


def _identifier(key: str, value: object) -> None:
    if not isinstance(value, str) or _TOKENISH.fullmatch(value) is None:
        raise MetadataNotIdentifiersError(f"metadata {key} is not an identifier")


def check(metadata: Mapping[str, object]) -> dict[str, object]:
    out: dict[str, object] = {}
    for key, value in metadata.items():
        if key == "source":
            if value not in _SOURCES:
                raise MetadataNotIdentifiersError("metadata source is not a known source")
        elif key == "step":
            if not isinstance(value, int) or isinstance(value, bool) or not -1 <= value <= 1_000_000:
                raise MetadataNotIdentifiersError("metadata step is not a step number")
        elif key == "segment":
            # Core's segment number of the execution that wrote the checkpoint (ADR-0003 am. 2).
            if not isinstance(value, int) or isinstance(value, bool) or not 1 <= value <= 1_000_000:
                raise MetadataNotIdentifiersError("metadata segment is not a segment number")
        elif key == "parents":
            if not isinstance(value, Mapping) or len(value) > 16:
                raise MetadataNotIdentifiersError("metadata parents is not a map of ids")
            for ns, parent in value.items():
                _identifier("parents", ns)
                _identifier("parents", parent)
            value = dict(value)
        elif key in ("assessment_version_id", "run_id"):
            if not ids.is_uuid(value):
                raise MetadataNotIdentifiersError(f"metadata {key} is not a UUID")
        elif key == "graph_version":
            if not isinstance(value, str) or ids.VERSION.fullmatch(value) is None:
                raise MetadataNotIdentifiersError("metadata graph_version is not a version")
        elif key == "graph":
            if not isinstance(value, str) or ids.GRAPH.fullmatch(value) is None:
                raise MetadataNotIdentifiersError("metadata graph is not a graph name")
        else:
            raise MetadataNotIdentifiersError("a metadata key is not on the allowlist")
        out[key] = value
    return out
