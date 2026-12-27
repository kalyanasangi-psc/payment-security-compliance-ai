"""Tests for the scan exception check (needs PyYAML, like test_k8s_policy_lint.py)."""

from __future__ import annotations

import datetime as dt
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import scan_exceptions_lint as lint  # noqa: E402

DECISIONS = "| D-90 | Exception for CVE-2026-12345 | file | Approved 2026-01-01 by the product owner |\n"
DECISIONS += "| D-25 | Exception for AWS-0132 | file | Approved 2026-01-01 by the product owner |\n"
DECISIONS += "| D-26 | Exceptions for AWS-0015 and AWS-0095 | file | Approved 2026-01-01 by the product owner |\n"
DECISIONS += "| D-27 | Exception for AWS-0095 | file | Approved 2026-01-01 by the product owner |\n"


class ScanExceptionsLintTest(unittest.TestCase):
    def check(self, **changes: Any) -> list[str]:
        entry = {
            "id": "CVE-2026-12345",
            "paths": ["a/uv.lock"],
            "purls": ["pkg:pypi/x@1.0.0"],
            "expired_at": dt.date(2026, 1, 31),
            "statement": "D-90: reason",
        } | changes
        vulnerabilities = [{k: v for k, v in entry.items() if v is not None}]
        return lint.problems({"vulnerabilities": vulnerabilities, "misconfigurations": lint.MISCONFIGURATIONS}, DECISIONS)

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
        whole = {"vulnerabilities": [], "misconfigurations": lint.MISCONFIGURATIONS}
        self.assertEqual(lint.problems(whole, DECISIONS), [])
        self.assertTrue(lint.problems(whole | {"secrets": [{"id": "x"}]}, DECISIONS))
        self.assertTrue(lint.problems(whole, DECISIONS.replace("D-25", "D-27")))
        self.assertTrue(lint.problems(whole, DECISIONS.replace("AWS-0095", "AWS-0096")))
        one, *rest = lint.MISCONFIGURATIONS
        self.assertTrue(lint.problems(whole | {"misconfigurations": rest}, DECISIONS))
        for change in (
            [],
            [one, *rest, one | {"id": "AWS-0086"}],
            [one | {"id": "AWS-0086"}, *rest],
            [one | {"paths": [*one["paths"], "infrastructure/modules/s3-evidence/main.tf"]}, *rest],
            [one | {"paths": ["**"]}, *rest],
            [{"id": "AWS-0132"}, *rest],
        ):
            self.assertTrue(lint.problems(whole | {"misconfigurations": change}, DECISIONS), change)

    def test_ignore_comments(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "main.tf"
            file.write_text("# plain\n")
            self.assertEqual(lint.inline(Path(tmp)), [])
            for text in ("#trivy:ignore:AWS-0132", "# tfsec:ignore:*"):
                file.write_text(text)
                self.assertTrue(lint.inline(Path(tmp)), text)


if __name__ == "__main__":
    unittest.main()
