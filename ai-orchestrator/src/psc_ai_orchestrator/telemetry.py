"""No external tracing (ADR-0013 rev 3; LLD §5.4: external tracing SDKs blocked).

LangChain pulls in the LangSmith SDK. Every ``LANGSMITH_*`` and ``LANGCHAIN_*`` variable is removed
from the environment and tracing is forced off, before LangChain is imported (the package
``__init__`` calls :func:`scrub_environment`) and again explicitly by every entry point
(:func:`disable_tracing`). This module must not import LangChain or LangSmith at import time.
"""

from __future__ import annotations

import os

_PREFIXES = ("LANGSMITH_", "LANGCHAIN_")
_OFF = {"LANGSMITH_TRACING": "false", "LANGSMITH_TRACING_V2": "false", "LANGCHAIN_TRACING_V2": "false"}


def scrub_environment() -> None:
    for name in [n for n in os.environ if n.upper().startswith(_PREFIXES)]:
        del os.environ[name]
    os.environ.update(_OFF)


def disable_tracing() -> None:
    """Scrubs the environment and switches LangSmith's global tracing flag off."""
    scrub_environment()
    from langsmith import run_trees

    run_trees.configure(enabled=False)


def tracing_enabled() -> bool:
    from langsmith import utils

    return bool(utils.tracing_is_enabled())
