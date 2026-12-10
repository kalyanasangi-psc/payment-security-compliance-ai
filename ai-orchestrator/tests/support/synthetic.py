"""Synthetic prohibited values assembled at run time (nothing secret-looking is committed)."""

from __future__ import annotations

import importlib.util
import secrets
import sys
from pathlib import Path
from types import ModuleType

REPO = Path(__file__).resolve().parents[3]


def luhn(body: str) -> str:
    total = 0
    for i, ch in enumerate(reversed(body)):
        d = int(ch) * (2 if i % 2 == 0 else 1)
        total += d - 9 if d > 9 else d
    return body + str((10 - total % 10) % 10)


def test_pan() -> str:
    """A test-range card number (issuer 411111) with a valid check digit."""
    return luhn("411111" + "".join(secrets.choice("0123456789") for _ in range(9)))


test_pan.__test__ = False  # type: ignore[attr-defined]


def dlp_corpus() -> ModuleType:
    """The DLP library's seeded synthetic corpus (libs/psc-dlp/tests/dlp/corpus.py)."""
    path = REPO / "libs" / "psc-dlp" / "tests" / "dlp" / "corpus.py"
    spec = importlib.util.spec_from_file_location("psc_dlp_corpus", path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["psc_dlp_corpus"] = module
    spec.loader.exec_module(module)
    return module
