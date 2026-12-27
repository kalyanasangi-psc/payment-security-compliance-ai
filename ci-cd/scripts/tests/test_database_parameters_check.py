"""Tests of the parts of database_parameters_check.py that need no container."""

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import database_parameters_check as check  # noqa: E402

GOOD = """LOG:  connection authorized: user=postgres
FATAL:  password authentication failed for user "refused"
LOG:  audit line
ERROR:  duplicate key value violates unique constraint "t_pkey"
LOG:  duration: 0.1 ms  execute <unnamed>: SELECT $1::text
LOG:  disconnection: session time: 0:00:00.010
"""


class DatabaseParametersCheckTest(unittest.TestCase):
    def test_only_what_rds_alone_knows_is_left_out(self) -> None:
        settings = json.loads(check.SETTINGS.read_text(encoding="utf-8"))["parameters"]
        plain, skipped = check.split(settings)
        self.assertEqual(
            skipped,
            [
                *("pgaudit.log", "pgaudit.log_parameter", "rds.accepted_password_auth_method", "rds.force_ssl"),
                "shared_preload_libraries",
            ],
        )
        self.assertEqual({**plain, **{name: settings[name] for name in skipped}}, settings)

    def test_a_value_or_a_missing_line_is_a_problem(self) -> None:
        self.assertEqual(check.log_problems(GOOD), [])
        self.assertEqual(len(check.log_problems(GOOD + f"ERROR:  invalid input: {check.MARKER}\n")), 1)
        for line in GOOD.splitlines(keepends=True):
            self.assertEqual(len(check.log_problems(GOOD.replace(line, ""))), 1, line)
        self.assertEqual(len(check.log_problems("")), 6)

    def test_the_image_is_pinned(self) -> None:
        self.assertRegex(check.image(), r"^postgres@sha256:[0-9a-f]{64}$")


if __name__ == "__main__":
    unittest.main()
