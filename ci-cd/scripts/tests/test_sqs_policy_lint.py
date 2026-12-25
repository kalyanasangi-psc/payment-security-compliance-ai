"""Tests for the queue policy linter and its render check (standard library only; run with python3 -I)."""

from __future__ import annotations

import copy
import json
import shutil
import sys
import tempfile
import unittest
from collections.abc import Callable
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import kms_policy_lint as kms  # noqa: E402
import sqs_policy_lint as sqs  # noqa: E402
import sqs_render_check as render  # noqa: E402

ROLE = "arn:aws:iam::${core_account_id}:role/"


class SqsPolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory())) / "sqs"
        shutil.copytree(sqs.DEFAULT_DIR, self.dir)

    def edit(self, name: str, change: Callable[[Any], None]) -> None:
        path = self.dir / name
        document = json.loads(path.read_text())
        change(document)
        path.write_text(json.dumps(document))

    def assert_problem(self, message: str) -> None:
        errors = sqs.lint(self.dir)
        self.assertTrue(any(message in e for e in errors), errors)

    def test_reviewed_policies_pass(self) -> None:
        self.assertEqual(sqs.lint(sqs.DEFAULT_DIR), [])

    def test_who_may_use_each_queue(self) -> None:
        """Written out from the policies, so that a change of the linter's own table fails here."""
        scanner, launcher, dlp = (ROLE + f"psc-{name}" for name in ("scanner", "parser-launcher", "dlp-stage"))
        table = {
            "scan": ({"Service": "s3.amazonaws.com"}, {"AWS": scanner}),
            "parse": ({"AWS": scanner}, {"AWS": launcher}),
            "dlp": ({"AWS": launcher}, {"AWS": dlp}),
            "scan-dead": ({"AWS": scanner}, None),
            "parse-dead": ({"AWS": launcher}, None),
            "dlp-dead": ({"AWS": dlp}, None),
        }
        for name, (sender, receiver) in table.items():
            policy = json.loads((sqs.DEFAULT_DIR / f"{name}-queue.json").read_text())
            allows = [s for s in policy["Statement"] if s["Effect"] == "Allow"]
            by_action = {a: s["Principal"] for s in allows for a in kms.as_list(s["Action"])}
            wanted = {"sqs:SendMessage": sender}
            if receiver:
                for action in ("sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility"):
                    wanted[action] = receiver
            self.assertEqual(by_action, wanted)

    def test_the_protections_each_queue_must_have(self) -> None:
        """Written out in full, not taken from the linter, so that weakening both together fails here."""
        scanner, launcher, dlp = (ROLE + f"psc-{name}" for name in ("scanner", "parser-launcher", "dlp-stage"))
        receive = ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility"]
        bucket = {"ArnNotEquals": {"aws:SourceArn": "arn:aws:s3:::${quarantine_bucket}"}}

        def unless(role: str) -> dict[str, Any]:
            return {"ArnNotEquals": {"aws:PrincipalArn": role}}

        outside = {"StringNotEquals": {"aws:SourceVpce": ["${sqs_endpoint_ids}"]}}
        for name, others, receiver in (
            ("scan", bucket, scanner),
            ("parse", unless(scanner), launcher),
            ("dlp", unless(launcher), dlp),
            ("scan-dead", unless(scanner), None),
            ("parse-dead", unless(launcher), None),
            ("dlp-dead", unless(dlp), None),
        ):
            with self.subTest(queue=name):
                expected = {
                    "SendingByOthers": ("sqs:SendMessage", others),
                    "OutsideTheCellsEndpoints": (receive if name == "scan" else ["sqs:SendMessage", *receive], outside),
                    "PlaintextTransport": ("sqs:*", {"Bool": {"aws:SecureTransport": "false"}}),
                    "AdministrationByOthers": (
                        ["sqs:AddPermission", "sqs:RemovePermission", "sqs:SetQueueAttributes", "sqs:DeleteQueue"],
                        unless(ROLE + "psc-iac-deployer"),
                    ),
                    "PurgingAndMoving": (["sqs:PurgeQueue", "sqs:StartMessageMoveTask"], None),
                }
                if receiver:
                    expected["ReceivingByOthers"] = (receive, unless(receiver))
                else:
                    expected["Receiving"] = (receive, None)
                policy = json.loads((sqs.DEFAULT_DIR / f"{name}-queue.json").read_text())
                denies = [s for s in policy["Statement"] if s["Effect"] == "Deny"]
                self.assertEqual({s["Sid"]: (s["Action"], s.get("Condition")) for s in denies}, expected)
                for statement in denies:
                    self.assertEqual(statement["Principal"], "*")
                    self.assertEqual(statement["Resource"], "arn:aws:sqs:${region}:${core_account_id}:${queue}")

    def test_every_statement_is_required_and_exact(self) -> None:
        for name in sqs.QUEUES:
            path = self.dir / f"{name}-queue.json"
            original = json.loads(path.read_text())
            for i, statement in enumerate(original["Statement"]):
                sid = statement["Sid"]
                with self.subTest(queue=name, sid=sid):
                    removed = copy.deepcopy(original)
                    del removed["Statement"][i]
                    path.write_text(json.dumps(removed))
                    self.assert_problem(f"{name}: missing statement {sid}")
                    narrowed = copy.deepcopy(original)
                    narrowed["Statement"][i].setdefault("Condition", {})["StringLike"] = {"aws:PrincipalTag/x": "y"}
                    path.write_text(json.dumps(narrowed))
                    self.assert_problem(f"{name}: {sid}: not one of the exact statements")
            path.write_text(json.dumps(original))

    def test_wider_access(self) -> None:
        for principal in (
            "*",
            {"AWS": "*"},
            {"AWS": ROLE + "psc-ai-orchestrator"},
            {"AWS": [ROLE + "psc-scanner", ROLE + "psc-core"]},
            {"Service": "sns.amazonaws.com"},
        ):
            with self.subTest(principal=principal):
                self.edit("dlp-queue.json", lambda p, w=principal: p["Statement"][0].update(Principal=w))
                self.assert_problem("dlp: Sender: not one of the exact")
        extra = sqs.statement("Extra", "Allow", {"AWS": ROLE + "psc-core"}, "sqs:ReceiveMessage")
        self.edit("parse-queue.json", lambda p: p["Statement"].append(extra))
        self.assert_problem("parse: Extra: not one of the exact")
        self.edit("parse-queue.json", lambda p: p["Statement"].append(dict(p["Statement"][0], Principal="*")))
        self.assert_problem("parse: statement without a unique Sid")

    def test_manifest_disagrees_with_the_code(self) -> None:
        self.edit("manifest.json", lambda m: m["queues"][2].update(receiver=ROLE + "psc-core"))
        self.assert_problem("dlp: sender or receiver differs")

    def test_placeholders_duplicates_and_missing_queues(self) -> None:
        path = self.dir / "dlp-queue.json"
        text = path.read_text()
        path.write_text(text.replace("${region}", "${dr_region}"))
        self.assert_problem("undeclared placeholder ${dr_region}")
        path.write_text(text.replace('"Version"', '"Version": "2012-10-17", "Version"', 1))
        self.assert_problem("duplicate JSON keys")
        path.write_text(text)
        (self.dir / "other-queue.json").write_text("{}")
        self.assert_problem("files not listed ['other-queue.json']")
        self.edit("manifest.json", lambda m: m["queues"].pop())
        self.assert_problem("the queues must be")

    def test_aws_quotas(self) -> None:
        one = {"Action": ["a"], "Condition": {"Bool": {"k": "v"}}}
        self.assertEqual(sqs.quota_problems({"Statement": [one] * 10}), [])
        self.assertEqual(sqs.quota_problems({"Statement": [one] * 11}), ["11 conditions, AWS allows 10"])
        self.assertEqual(sqs.quota_problems({"Statement": [{"Action": "a"}] * 21}), ["21 statements, AWS allows 20"])
        self.assertEqual(sqs.quota_problems({"Statement": [{"Action": ["a"] * 8}]}), ["8 actions in a statement, AWS allows 7"])
        self.assertIn("bytes", sqs.quota_problems({"Id": "x" * 8192, "Statement": []})[0])


class SqsRenderCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self.rendered = {}
        for name in sqs.QUEUES:
            text = (sqs.DEFAULT_DIR / f"{name}-queue.json").read_text()
            values = {"queue": f"psc-cell-1-dev-ingest-{name}", "core_account_id": "1" * 12, "region": "eu-central-1",
                      "quarantine_bucket": render.BUCKET, "sqs_endpoint_ids": '", "'.join(render.ENDPOINTS)}  # fmt: skip
            self.rendered[name] = kms.fill(text, values)

    def test_correct_rendering_passes(self) -> None:
        self.assertEqual(render.problems(self.rendered), [])

    def test_differences_are_found(self) -> None:
        good = dict(self.rendered)
        for old, new in (("1" * 12, "2" * 12), (render.ENDPOINTS[1], "vpce-0bbbbbbbbbbbbbbbb"), ("-dev-", "-prod-")):
            self.rendered = good | {"dlp": good["dlp"].replace(old, new)}
            self.assertEqual(render.problems(self.rendered), ["dlp: differs from the reviewed template"])
        swapped = good | {"dlp": good["parse"], "parse": good["dlp"]}
        self.assertEqual(len(render.problems(swapped)), 2)
        self.assertEqual(len(render.problems({k: v for k, v in good.items() if k != "dlp"})), 1)

    def test_placeholder_left(self) -> None:
        self.rendered["dlp"] = self.rendered["dlp"].replace("1" * 12, "${core_account_id}", 1)
        self.assertIn("dlp: placeholder left in the policy", render.problems(self.rendered))


if __name__ == "__main__":
    unittest.main()
