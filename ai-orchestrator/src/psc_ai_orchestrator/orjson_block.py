"""Keeps the service from running orjson (CVE-2026-120506, CVE-2026-111182, CVE-2026-111186).

``langgraph-sdk`` and ``langsmith`` need orjson to be importable, but this service uses neither its
serializer nor its parser: the first only talks to remote LangGraph servers, the second only uploads
traces, which are off (ADR-0013 rev 3). No fixed release exists, so both functions are replaced by ones
that refuse. This is the basis of the scan exception in ``ci-cd/trivyignore.yaml``; remove both together
once a fixed release is in the lock file.

The package ``__init__`` calls :func:`block_orjson` before anything imports LangChain. Module-level
names that took the functions earlier are corrected too. Development tools in the same environment (mypy)
do not import this package and are not covered; they read our own code only.
"""

from __future__ import annotations

import logging
import sys
from typing import Any, NoReturn

import orjson

MESSAGE = "SECURITY: orjson call blocked"
_ORIGINALS = (orjson.dumps, orjson.loads)
_LOG = logging.getLogger(__name__)


class OrjsonBlockedError(RuntimeError):
    """Something tried to serialize or parse with orjson."""


def _refuse(*_args: Any, **_kwargs: Any) -> NoReturn:
    # Logged as well, because a library may swallow the exception. Never the arguments: they are data.
    _LOG.error(MESSAGE)
    raise OrjsonBlockedError(MESSAGE)


def block_orjson() -> None:
    for module in (orjson, sys.modules["orjson.orjson"]):
        for name in ("dumps", "loads"):
            setattr(module, name, _refuse)
    for key, module in list(sys.modules.items()):
        # sys.modules may hold objects that are not modules.
        names = getattr(module, "__dict__", None)
        if key == __name__ or not isinstance(names, dict):
            continue
        for name, value in list(names.items()):
            if any(value is original for original in _ORIGINALS):
                setattr(module, name, _refuse)
