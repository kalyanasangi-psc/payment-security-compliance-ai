"""Tests for the scan exception check (needs PyYAML, like test_k8s_policy_lint.py)."""

from __future__ import annotations

import datetime as dt
import sys
import unittest
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import scan_exceptions_lint as lint  # noqa: E402

DECISIONS = "| D-90 | Exception for CVE-2026-12345 | file | Approved 2026-01-01 by the product owner |\n"


class ScanExceptionsLintTest(unittest.TestCase):
    def check(self, **changes: Any) -> list[str]:
        entry = {
            "id": "CVE-2026-12345",
            "paths": ["a/uv.lock"],
            "purls": ["pkg:pypi/x@1.0.0"],
            "expired_at": dt.date(2026, 1, 31),
            "statement": "D-90: reason",
        } | changes
        return lint.problems({"vulnerabilities": [{k: v for k, v in entry.items() if v is not None}]}, DECISIONS)

    def test_a_narrow_expiring_entry_passes(self) -> None:
        self.assertEqual(self.check(), [])

    def test_repository_file_passes(self) -> None:
        self.assertEqual(lint.main(), 0)

    def test_missing_fields(self) -> None:
        for field in lint.FIELDS:
            self.assertTrue(self.check(**{field: None}), field)

    def test_too_wide_or_unapproved(self) -> None:
        for change in (
            {"paths": []},
            {"paths": ["**"]},
            {"purls": ["pkg:pypi/x"]},
            {"purls": ["pkg:pypi/*@1.0.0"]},
            {"id": "CVE-2026-99999"},
            {"id": "GHSA-*"},
            {"statement": "no decision"},
            {"statement": "D-91: not in the register"},
            {"expired_at": dt.date(2026, 2, 1)},
            {"expired_at": "2026-01-31"},
        ):
            self.assertTrue(self.check(**change), change)

    def test_other_kinds_of_exception(self) -> None:
        self.assertTrue(lint.problems({"vulnerabilities": [], "secrets": [{"id": "x"}]}, DECISIONS))


if __name__ == "__main__":
    unittest.main()
