"""Tests for the release gate 18 report (standard library only; run with python3 -I)."""

from __future__ import annotations

import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import gate18_report as gate18  # noqa: E402


def compat(pack: str, status: str, issues: list[dict[str, str]] | None = None) -> dict:
    return {"tool": "psc-pack", "command": "compat", "pack": pack, "status": status, "issues": issues or []}


class Gate18ReportTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        self.inputs = self.tmp / "gate-18"
        self.inputs.mkdir()
        self.output = self.tmp / "gate-18.json"

    def write(self, name: str, data: dict) -> None:
        (self.inputs / f"{name}.json").write_text(json.dumps(data), encoding="utf-8")

    def run_main(self) -> int:
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return gate18.main(["gate18", str(self.inputs), str(self.output)])

    def test_every_pack_passing_passes(self) -> None:
        self.write("a", compat("a@1.0.0", "pass"))
        self.write("b", compat("b@2.0.0", "pass"))
        self.assertEqual(self.run_main(), 0)
        report = json.loads(self.output.read_text(encoding="utf-8"))
        self.assertTrue(report["passed"])
        self.assertEqual([p["pack"] for p in report["packs"]], ["a@1.0.0", "b@2.0.0"])

    def test_a_failing_pack_fails_and_messages_are_not_copied(self) -> None:
        self.write(
            "a",
            compat(
                "a@1.0.0",
                "fail",
                [{"code": "RUNTIME_RANGE", "file": "x", "location": "", "message": "synthetic-detail-not-copied"}],
            ),
        )
        self.assertEqual(self.run_main(), 1)
        text = self.output.read_text(encoding="utf-8")
        self.assertNotIn("synthetic-detail-not-copied", text)
        self.assertEqual(json.loads(text)["packs"][0]["issueCodes"], ["RUNTIME_RANGE"])

    def test_no_packs_or_foreign_input_never_passes(self) -> None:
        self.assertEqual(self.run_main(), 1)
        self.write("a", {"tool": "other"})
        self.assertEqual(self.run_main(), 2)


if __name__ == "__main__":
    unittest.main()
