"""Short names instead of ids for everything a model reads.

The model gets ``evidence-1`` or ``message-2`` where the platform has a UUID. A name is easier to repeat
without a mistake, says nothing about the database, and never looks like something else: about 1 in 750
UUIDs holds digits that DLP takes for a card number and cuts out. Names belong to one
call; in the answer they become the ids again, in the members that hold ids only, before it is checked.
"""

from __future__ import annotations

import re
from copy import deepcopy
from typing import Any

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.gateway.types import Data, Part

_KINDS = {"evidenceId": "evidence", "messageId": "message"}
_HOLDERS = frozenset({*_KINDS, "source", "ref"})
_LISTS = frozenset({"evidenceIds"})
_NAME = re.compile(r"^(evidence|message)-[0-9]{1,4}$")
NAME_PATTERN = r"^(evidence|message)-[0-9]{1,4}$"


class ShortNames:
    def __init__(self) -> None:
        self._names: dict[str, str] = {}  # id -> name
        self._ids: dict[str, str] = {}

    def _name(self, kind: str, value: str) -> str:
        known = self._names.get(value)
        if known is None:
            known = f"{kind}-{sum(n.startswith(kind) for n in self._names.values()) + 1}"
            self._names[value] = known
            self._ids[known] = value
        return known

    def _hide(self, value: object) -> object:
        if isinstance(value, dict):
            return {
                k: self._name(_KINDS[k], v) if k in _KINDS and ids.is_uuid(v) else self._hide(v)
                for k, v in value.items()
            }
        if isinstance(value, list):
            return [self._hide(v) for v in value]
        return value

    def hide(self, parts: tuple[Part, ...]) -> tuple[Part, ...]:
        return tuple(
            Data(p.label, p.trust, self._hide(p.content)) if isinstance(p, Data) else p for p in parts
        )

    def restore(self, answer: Any) -> Any:
        """The answer with ids again. A name that was not given is left: it is no id and fails the checks."""
        if isinstance(answer, dict):
            return {
                k: self._id(v)
                if k in _HOLDERS
                else [self._id(i) for i in v]
                if k in _LISTS and isinstance(v, list)
                else self.restore(v)
                for k, v in answer.items()
            }
        if isinstance(answer, list):
            return [self.restore(v) for v in answer]
        return answer

    def _id(self, value: Any) -> Any:
        if isinstance(value, str) and _NAME.fullmatch(value):
            return self._ids.get(value, value)
        return self.restore(value)


def named_schema(schema: dict[str, Any]) -> dict[str, Any]:
    """The answer's schema as the model gets it: names where ids stand."""

    def change(value: Any) -> None:
        if isinstance(value, dict):
            if value.get("pattern") == ids.UUID.pattern:
                value["pattern"] = NAME_PATTERN
            for v in value.values():
                change(v)
        elif isinstance(value, list):
            for v in value:
                change(v)

    out = deepcopy(schema)
    change(out)
    return out
