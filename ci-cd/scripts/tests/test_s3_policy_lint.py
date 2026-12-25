"""Tests for the bucket policy linter and its render check (standard library only; run with python3 -I)."""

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
import s3_policy_lint as s3  # noqa: E402
import s3_render_check as render  # noqa: E402

ROLE = "arn:aws:iam::${core_account_id}:role/"


class S3PolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory())) / "s3"
        shutil.copytree(s3.DEFAULT_DIR, self.dir)

    def edit(self, name: str, change: Callable[[Any], None]) -> None:
        path = self.dir / name
        document = json.loads(path.read_text())
        change(document)
        path.write_text(json.dumps(document))

    def statement(self, bucket: str, sid: str, change: Callable[[dict[str, Any]], None]) -> None:
        self.edit(f"{bucket}-bucket.json", lambda p: change(next(s for s in p["Statement"] if s["Sid"] == sid)))

    def grant(self, bucket: str, role: str, *actions: str) -> None:
        """A consistent change of manifest and policy, as someone widening access would make it."""

        def change(manifest: dict[str, Any]) -> None:
            spec = next(b for b in manifest["buckets"] if b["name"] == bucket)
            spec["grants"].append({"principal": ROLE + role, "actions": list(actions)})
            holders, _ = s3.grants_of(spec)

            def rewrite(policy: dict[str, Any]) -> None:
                allows = [s for s in policy["Statement"] if s["Effect"] == "Allow"]
                allows.append(
                    {"Sid": "Added", "Effect": "Allow", "Principal": {"AWS": ROLE + role}, "Action": list(actions),
                     "Resource": s3.OBJECTS}
                )  # fmt: skip
                denies = [{"Sid": sid, **body} for sid, body in s3.expected_denies(bucket, holders).items()]
                policy["Statement"] = allows + denies

            self.edit(spec["file"], rewrite)

        self.edit("manifest.json", change)

    def assert_problem(self, message: str) -> None:
        errors = s3.lint(self.dir)
        self.assertTrue(any(message in e for e in errors), errors)

    def test_reviewed_policies_pass(self) -> None:
        self.assertEqual(s3.lint(s3.DEFAULT_DIR), [])

    def test_every_deny_is_required_and_exact(self) -> None:
        for bucket in s3.BUCKETS:
            path = self.dir / f"{bucket}-bucket.json"
            original = json.loads(path.read_text())
            for i, statement in enumerate(original["Statement"]):
                if statement["Effect"] != "Deny":
                    continue
                with self.subTest(bucket=bucket, sid=statement["Sid"]):
                    removed = copy.deepcopy(original)
                    del removed["Statement"][i]
                    path.write_text(json.dumps(removed))
                    self.assert_problem(f"{bucket}: missing Deny {statement['Sid']}")
                    narrowed = copy.deepcopy(original)
                    condition = narrowed["Statement"][i].setdefault("Condition", {})
                    condition.setdefault("StringEquals", {})["aws:PrincipalTag/x"] = "y"
                    path.write_text(json.dumps(narrowed))
                    self.assert_problem(f"{bucket}: {statement['Sid']}: not one of the exact Deny statements")
            path.write_text(json.dumps(original))

    def test_the_protections_each_bucket_must_have(self) -> None:
        """Written out, so that dropping one from the linter's own table fails here."""
        common = {"PlaintextTransport", "OldTls", "WritesByOthers", "ReadsByOthers", "DeletesByOthers",
                  "EveryOtherObjectAction", "Listing"}  # fmt: skip
        own_key = {"WritesWithAnotherEncryption", "WritesWithAnotherKey", "WritesWithCustomerKeys"}
        private = {"OutsideTheCellsEndpoints", "Overwrites"}
        expected = {
            "quarantine": common | own_key | {"OutsideTheCellsEndpointsExceptUploads"},
            "intermediate": common | own_key | private | {"OtherNames"},
            "evidence": common | private | {"WritesWithoutKms", "WritesWithoutTenantKey"},
        }
        for bucket, sids in expected.items():
            policy = json.loads((s3.DEFAULT_DIR / f"{bucket}-bucket.json").read_text())
            self.assertEqual({s["Sid"] for s in policy["Statement"] if s["Effect"] == "Deny"}, sids)

    def test_extra_deny_is_refused(self) -> None:
        self.edit("evidence-bucket.json", lambda p: p["Statement"].append({"Sid": "X", **s3.deny("s3:*", s3.OBJECTS)}))
        self.assert_problem("evidence: X: not one of the exact")

    def test_wildcards_and_foreign_principals_in_an_allow(self) -> None:
        for principal in ("*", {"AWS": "*"}, {"AWS": "arn:aws:iam::${core_account_id}:root"}, {"Service": "s3.amazonaws.com"},
                          {"AWS": ROLE + "psc-*"}, {"AWS": "arn:aws:iam::111111111111:role/psc-core"}):  # fmt: skip
            with self.subTest(principal=principal):
                self.statement("evidence", "Core", lambda s, p=principal: s.update(Principal=p))
                self.assert_problem("evidence: Core:")

    def test_grants_outside_the_manifest(self) -> None:
        self.statement("evidence", "Core", lambda s: s.update(Action=["s3:GetObject", "s3:PutObject"]))
        self.assert_problem("evidence: s3:PutObject is allowed to")

    def test_actions_never_granted(self) -> None:
        for action in ("s3:DeleteObjectVersion", "s3:GetObjectVersion", "s3:*", "s3:PutBucketPolicy", "s3:getobject"):
            with self.subTest(action=action):
                self.statement("evidence", "Core", lambda s, a=action: s.update(Action=a))
                self.assert_problem("is never granted")
        self.grant("evidence", "psc-core", "s3:DeleteObjectVersion")
        self.assert_problem("evidence: 's3:DeleteObjectVersion' is never granted")

    def test_allow_with_a_condition_or_not_action(self) -> None:
        self.statement("evidence", "Core", lambda s: s.update(Condition={"Bool": {"aws:SecureTransport": "true"}}))
        self.assert_problem("evidence: Core: an Allow names")

    def test_grant_on_the_bucket_itself(self) -> None:
        self.statement("quarantine", "UploadService", lambda s: s.update(Resource=s3.BUCKET))
        self.assert_problem("grants apply to the bucket's objects only")

    def test_ai_service_is_never_granted_access(self) -> None:
        self.grant("evidence", "psc-ai-orchestrator", "s3:GetObject")
        self.assert_problem("role/psc-ai-orchestrator' is not allowed")

    def test_a_second_holder_of_a_fixed_right(self) -> None:
        for bucket, role, action in (("evidence", "psc-core", "s3:PutObject"), ("evidence", "psc-core", "s3:DeleteObject"),
                                     ("quarantine", "psc-upload", "s3:GetObject"), ("intermediate", "psc-upload", "s3:PutObject"),
                                     ("intermediate", "psc-scanner", "s3:GetObject"),
                                     ("intermediate", "psc-scanner", "s3:PutObject"),
                                     ("quarantine", "psc-scanner", "s3:PutObject"),
                                     ("quarantine", "psc-parser-launcher", "s3:PutObject"),
                                     ("evidence", "psc-parser-launcher", "s3:PutObject")):  # fmt: skip
            with self.subTest(bucket=bucket, action=action):
                self.grant(bucket, role, action)
                self.assert_problem(f"{bucket}: {action} is only for")

    def test_the_sweeper_only_deletes_and_never_evidence(self) -> None:
        for bucket, action in (("quarantine", "s3:GetObject"), ("intermediate", "s3:GetObject"),
                               ("quarantine", "s3:PutObject"), ("evidence", "s3:DeleteObject"),
                               ("evidence", "s3:GetObject")):  # fmt: skip
            with self.subTest(bucket=bucket, action=action):
                self.grant(bucket, "psc-sweeper", action)
                self.assert_problem(f"{bucket}: {ROLE}psc-sweeper may only delete, and never evidence")
        self.grant("quarantine", "psc-upload", "s3:DeleteObject")
        self.assert_problem("quarantine: s3:DeleteObject is only for")

    def test_reader_of_originals_that_writes_evidence(self) -> None:
        self.grant("quarantine", "psc-dlp-stage", "s3:GetObject")
        self.assert_problem("may read quarantined originals and write evidence")

    def test_role_without_the_key(self) -> None:
        self.grant("quarantine", "psc-collector", "s3:PutObject")
        self.assert_problem("role/psc-collector holds s3:PutObject but not kms:GenerateDataKey")
        self.grant("evidence", "psc-dlp-stage", "s3:GetObject")
        self.assert_problem("role/psc-dlp-stage holds s3:GetObject but not kms:Decrypt on the tenant key")

    def test_placeholders_duplicates_and_missing_buckets(self) -> None:
        path = self.dir / "evidence-bucket.json"
        text = path.read_text()
        path.write_text(text.replace("${region}", "${dr_region}"))
        self.assert_problem("undeclared placeholder ${dr_region}")
        path.write_text(text.replace('"Version"', '"Version": "2012-10-17", "Version"', 1))
        self.assert_problem("duplicate JSON keys")
        path.write_text(text)
        self.edit("manifest.json", lambda m: m["buckets"].pop())
        self.assert_problem("the buckets must be")


class S3RenderCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self.rendered = {}
        for name in s3.BUCKETS:
            text = (s3.DEFAULT_DIR / f"{name}-bucket.json").read_text()
            values = {"bucket": f"psc-cell-1-dev-{name}-eu-central-1-a1b2c3d4", "core_account_id": "1" * 12,
                      "region": "eu-central-1", "quarantine_key_arn": render.KEY,
                      "s3_endpoint_ids": '", "'.join(render.endpoints(name))}  # fmt: skip
            self.rendered[name] = kms.fill(text, values)

    def test_correct_rendering_passes(self) -> None:
        self.assertEqual(render.problems(self.rendered), [])

    def test_differences_are_found(self) -> None:
        good = dict(self.rendered)
        for old, new in (("1" * 12, "2" * 12), (render.ENDPOINTS[1], "vpce-0bbbbbbbbbbbbbbbb"), ("eu-central-1", "eu-west-1")):
            self.rendered = good | {"evidence": good["evidence"].replace(old, new)}
            self.assertEqual(render.problems(self.rendered), ["evidence: differs from the reviewed template"])
        swapped = good | {"evidence": good["intermediate"], "intermediate": good["evidence"]}
        self.assertEqual(len(render.problems(swapped)), 2)
        self.assertEqual(len(render.problems({k: v for k, v in good.items() if k != "evidence"})), 1)

    def test_placeholder_left(self) -> None:
        self.rendered["evidence"] = self.rendered["evidence"].replace("1" * 12, "${core_account_id}", 1)
        self.assertIn("evidence: placeholder left in the policy", render.problems(self.rendered))


if __name__ == "__main__":
    unittest.main()
