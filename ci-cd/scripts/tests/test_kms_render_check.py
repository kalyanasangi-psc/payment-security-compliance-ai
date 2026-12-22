"""Tests for the rendered key policy check (standard library only; run with python3 -I)."""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import kms_policy_lint as kms  # noqa: E402
import kms_render_check as check  # noqa: E402


class KmsRenderCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self.manifest = kms.load((kms.DEFAULT_DIR / "manifest.json").read_text(encoding="utf-8"))
        self.rendered = {}
        for name, spec in check.expected(self.manifest, "core").items():
            text = kms.fill((kms.DEFAULT_DIR / spec["file"]).read_text(encoding="utf-8"), spec.get("vars", {}))
            self.rendered[name] = kms.fill(text, check.VALUES)

    def assert_problem(self, message: str) -> None:
        errors = check.problems(self.rendered, self.manifest, "core")
        self.assertTrue(any(message in e for e in errors), errors)

    def change(self, name: str, edit) -> None:  # noqa: ANN001
        policy = json.loads(self.rendered[name])
        edit(policy)
        self.rendered[name] = json.dumps(policy)

    def test_correct_rendering_passes(self) -> None:
        self.assertEqual(check.problems(self.rendered, self.manifest, "core"), [])

    def test_every_non_tenant_key_has_one_account(self) -> None:
        names = [name for account in check.ACCOUNTS for name in check.expected(self.manifest, account)]
        wanted = [spec["name"] for spec in self.manifest["keys"] if spec["class"] != "tenant"]
        self.assertEqual(sorted(names), sorted(wanted))

    def test_missing_and_unexpected_keys(self) -> None:
        self.rendered["tenant"] = self.rendered.pop("quarantine")
        self.assert_problem("missing key quarantine")
        self.assert_problem("unexpected key tenant")

    def test_wrong_account_in_a_principal(self) -> None:
        self.rendered["job-signing"] = self.rendered["job-signing"].replace("1" * 12, "3" * 12)
        self.assert_problem("job-signing: differs from the reviewed template")

    def test_wrong_region(self) -> None:
        self.rendered["quarantine"] = self.rendered["quarantine"].replace("eu-central-1", "us-east-1")
        self.assert_problem("quarantine: differs from the reviewed template")

    def test_placeholder_left(self) -> None:
        self.rendered["quarantine"] = self.rendered["quarantine"].replace("1" * 12, "${core_account_id}", 1)
        self.assert_problem("placeholder left")

    def test_lost_condition(self) -> None:
        self.change("job-signing", lambda p: p["Statement"][1].pop("Condition"))
        self.assert_problem("job-signing: differs")

    def test_duplicate_json_key_is_an_error(self) -> None:
        self.rendered["quarantine"] = '{"Version": "2012-10-17", "Version": "2012-10-17"}'
        with self.assertRaises(kms.LintError):
            check.problems(self.rendered, self.manifest, "core")

    def test_two_policies_swapped(self) -> None:
        self.rendered["quarantine"], self.rendered["cell-database"] = self.rendered["cell-database"], self.rendered["quarantine"]
        self.assert_problem("quarantine: differs")


if __name__ == "__main__":
    unittest.main()
