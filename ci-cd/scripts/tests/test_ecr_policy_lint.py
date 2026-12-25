"""Tests for the repository policy linter and its render check (standard library only; run with python3 -I)."""

from __future__ import annotations

import copy
import json
import shutil
import sys
import tempfile
import unittest
import unittest.mock
from collections.abc import Callable
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import ecr_policy_lint as ecr  # noqa: E402
import ecr_render_check as render  # noqa: E402

CI = "arn:aws:iam::${ci_account_id}:role/"


class EcrPolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory())) / "ecr"
        shutil.copytree(ecr.DEFAULT_DIR, self.dir)

    def edit(self, name: str, change: Callable[[Any], None]) -> None:
        path = self.dir / name
        document = json.loads(path.read_text())
        change(document)
        path.write_text(json.dumps(document))

    def assert_problem(self, message: str) -> None:
        errors = ecr.lint(self.dir)
        self.assertTrue(any(message in e for e in errors), errors)

    def test_reviewed_policies_pass(self) -> None:
        self.assertEqual(ecr.lint(ecr.DEFAULT_DIR), [])

    def test_the_policies_written_out(self) -> None:
        """In full, not taken from the linter, so that weakening both together fails here."""
        pull = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
        push = ["ecr:CompleteLayerUpload", "ecr:InitiateLayerUpload", "ecr:PutImage", "ecr:UploadLayerPart"]
        writers = [CI + "psc-ci-image-pusher", CI + "psc-ci-image-signer"]
        settings = [
            "ecr:BatchDeleteImage", "ecr:DeleteLifecyclePolicy", "ecr:DeleteRepository", "ecr:DeleteRepositoryPolicy",
            "ecr:PutImageScanningConfiguration", "ecr:PutImageTagMutability", "ecr:PutLifecyclePolicy",
            "ecr:SetRepositoryPolicy", "ecr:UpdateImageStorageClass",
        ]  # fmt: skip
        only = {"ArnEquals": {"aws:PrincipalArn": ["${puller_role_arns}"]}}
        pullers = ("Allow", {"AWS": ["${core_account_roots}"]}, pull, only)
        administration = ("Deny", "*", settings, {"ArnNotEquals": {"aws:PrincipalArn": CI + "psc-iac-deployer"}})
        account = {"AWS": "arn:aws:iam::${ci_account_id}:root"}
        table = {
            "repository.json": {
                "Pullers": pullers,
                "Writers": ("Allow", account, pull + push, {"ArnEquals": {"aws:PrincipalArn": writers}}),
                "PushingByOthers": ("Deny", "*", push, {"ArnNotEquals": {"aws:PrincipalArn": writers}}),
                "Importing": ("Deny", "*", ["ecr:BatchImportUpstreamImage", "ecr:ReplicateImage"], None),
                "AdministrationByOthers": administration,
            },
            "replica.json": {
                "Pullers": pullers,
                "Pushing": ("Deny", "*", ["ecr:BatchImportUpstreamImage", *push], None),
                "AdministrationByOthers": administration,
            },
        }
        for name, expected in table.items():
            policy = json.loads((ecr.DEFAULT_DIR / name).read_text())
            actual = {s["Sid"]: (s["Effect"], s["Principal"], s["Action"], s.get("Condition")) for s in policy["Statement"]}
            self.assertEqual(actual, expected)
        self.assertEqual(ecr.PULLERS, {"psc-parser": "psc-parser-execution"})

    def test_every_statement_is_required_and_exact(self) -> None:
        for kind, name in ecr.KINDS.items():
            path = self.dir / name
            original = json.loads(path.read_text())
            for i, statement in enumerate(original["Statement"]):
                sid = statement["Sid"]
                with self.subTest(kind=kind, sid=sid):
                    removed = copy.deepcopy(original)
                    del removed["Statement"][i]
                    path.write_text(json.dumps(removed))
                    self.assert_problem(f"{kind}: missing statement {sid}")
                    narrowed = copy.deepcopy(original)
                    narrowed["Statement"][i].setdefault("Condition", {})["StringLike"] = {"aws:PrincipalTag/x": "y"}
                    path.write_text(json.dumps(narrowed))
                    self.assert_problem(f"{kind}: {sid}: not one of the exact statements")
            path.write_text(json.dumps(original))

    def test_wider_access(self) -> None:
        self.edit("repository.json", lambda p: p["Statement"][0].update(Principal="*"))
        self.assert_problem("home: Pullers: not one of the exact")
        extra = ecr.statement("Extra", "Allow", {"AWS": "arn:aws:iam::${ci_account_id}:root"}, "ecr:PutImage")
        self.edit("replica.json", lambda p: p["Statement"].append(extra))
        self.assert_problem("copy: Extra: not one of the exact")
        self.edit("replica.json", lambda p: p["Statement"].append(dict(p["Statement"][0], Principal="*")))
        self.assert_problem("copy: statement without a unique Sid")

    def test_the_home_policy_does_not_pass_for_a_copy(self) -> None:
        shutil.copyfile(self.dir / "repository.json", self.dir / "replica.json")
        self.assert_problem("copy: Writers: not one of the exact")
        self.assert_problem("copy: missing statement Pushing")

    def test_a_name_may_not_begin_another(self) -> None:
        more = ecr.PULLERS | {"psc-parser-test": "psc-core"}
        self.edit("manifest.json", lambda m: m.update(repositories=more))
        with unittest.mock.patch.object(ecr, "PULLERS", more):
            self.assert_problem("psc-parser is the beginning of psc-parser-test")

    def test_manifest_placeholders_and_files(self) -> None:
        for change, message in (
            ({"repositories": {"psc-parser": "psc-core"}}, "repositories differ"),
            ({"repositories": ecr.PULLERS | {"psc-core": "psc-core"}}, "repositories differ"),
            ({"policies": {"home": "repository.json", "copy": "repository.json"}}, "policies must be"),
            ({"deploymentVariables": []}, "deploymentVariables must be"),
        ):
            original = (self.dir / "manifest.json").read_text()
            self.edit("manifest.json", lambda m, c=change: m.update(c))
            self.assert_problem(message)
            (self.dir / "manifest.json").write_text(original)
        path = self.dir / "replica.json"
        text = path.read_text()
        path.write_text(text.replace("${ci_account_id}", "${core_account_id}"))
        self.assert_problem("undeclared placeholder ${core_account_id}")
        path.write_text(text.replace('"Version"', '"Version": "2012-10-17", "Version"', 1))
        self.assert_problem("duplicate JSON keys")
        path.write_text(text)
        (self.dir / "other.json").write_text("{}")
        self.assert_problem("the files must be")


class EcrRenderCheckTest(unittest.TestCase):
    def rendered(self, kind: str) -> dict[str, str]:
        accounts = ["1" * 12, "2" * 12]
        values = {
            "ci_account_id": "3" * 12,
            "core_account_roots": '", "'.join(f"arn:aws:iam::{a}:root" for a in accounts),
            "puller_role_arns": '", "'.join(f"arn:aws:iam::{a}:role/psc-parser-execution" for a in accounts),
        }
        text = (ecr.DEFAULT_DIR / ecr.KINDS[kind]).read_text()
        for name, value in values.items():
            text = text.replace(f"${{{name}}}", value)
        return {"psc-parser": text}

    def test_correct_rendering_passes(self) -> None:
        for kind in ecr.KINDS:
            self.assertEqual(render.problems(kind, self.rendered(kind)), [])

    def test_differences_are_found(self) -> None:
        self.assertEqual(len(render.problems("copy", self.rendered("home"))), 1)
        self.assertEqual(len(render.problems("home", {})), 1)
        text = self.rendered("home")["psc-parser"]
        for old, new in (("1" * 12, "4" * 12), ("psc-parser-execution", "*"), ("3" * 12, "${ci_account_id}")):
            self.assertTrue(render.problems("home", {"psc-parser": text.replace(old, new)}))


if __name__ == "__main__":
    unittest.main()
