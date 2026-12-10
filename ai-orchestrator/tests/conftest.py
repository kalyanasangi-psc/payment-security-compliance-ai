"""Shared test setup. Test support lives in ``tests/support`` (synthetic data only)."""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))


from collections.abc import Iterator  # noqa: E402

import pytest  # noqa: E402
from support.postgres import Postgres, running_postgres  # noqa: E402


@pytest.fixture(scope="session")
def postgres() -> Iterator[Postgres]:
    with running_postgres(pytest.fail) as db:
        yield db
