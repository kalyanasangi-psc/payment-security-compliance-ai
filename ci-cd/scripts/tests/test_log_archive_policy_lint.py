"""Tests for the linter of the log archive's bucket policies and its render check (standard library only; python3 -I)."""

from __future__ import annotations

import copy
import json
import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

sys.path[:0] = [str(Path(__file__).resolve().parents[1]), str(Path(__file__).resolve().parent)]

import log_archive_policy_lint as archive  # noqa: E402
import log_archive_render_check as render  # noqa: E402
import scp_policy_lint as scp  # noqa: E402
from policy_evaluator import matches  # noqa: E402

OBJECT_ACTIONS: list[str] = json.loads((Path(__file__).parent / "data" / "s3_object_actions.json").read_text())["actions"]
STORE = archive.kms.ROOT / "backend/src/main/java/com/psc/core/audit/internal/merkle/LocalAnchorStore.java"

CORE, OWNER = (f"arn:aws:iam::{account}:role/" for account in (render.CORE, render.ARCHIVE))
BATCHER, RESTORE, VERIFIER = CORE + "psc-audit-batcher", CORE + "psc-audit-restore", OWNER + "psc-audit-verifier"
DEPLOYER, PLAN = OWNER + "psc-iac-deployer", OWNER + "psc-iac-plan"
CLOUDTRAIL = "cloudtrail.amazonaws.com"
OTHERS = [
    CORE + "psc-core",
    CORE + "psc-audit-verifier",
    CORE + "psc-iac-deployer",
    OWNER + "psc-audit-batcher",
    OWNER + "OrganizationAccountAccessRole",
    OWNER + "Admin",
    BATCHER + "-2",
    f"arn:aws:iam::{render.ARCHIVE}:root",
    "arn:aws:iam::" + "9" * 12 + ":role/psc-audit-batcher",
    "logging.s3.amazonaws.com",
]
EVERYBODY = [BATCHER, RESTORE, VERIFIER, DEPLOYER, PLAN, CLOUDTRAIL, *OTHERS]

UUID, NUMBER = "0a1b2c3d-0000-4000-8000-00000000000f", "000000000042"
ANCHORS = {
    "0": [f"chains/platform/{NUMBER}.json", f"chains/tenant:{UUID}/{NUMBER}.json"],
    "1": [f"chains/platform/e0001/{NUMBER}.json", f"chains/tenant:{UUID}/e0001/{NUMBER}.json"],
    "9999": [f"chains/platform/e9999/{NUMBER}.json", f"chains/tenant:{UUID}/e9999/{NUMBER}.json"],
}
REPORT = f"restores/{UUID}/verification.json"
RECORDS = [
    f"restores/{UUID}/body.json",
    f"restores/{UUID}/steps/3.json",
    f"restores/{UUID}/approvals/kid-1/{'a' * 64}.sig",
]
ELSEWHERE = ["x", "chains/x", f"chains/other/{NUMBER}.json", f"chains/platform/{NUMBER}.json.bak", "AWSLogs/x"]
CREATE = {"s3:if-none-match": "*"}
TLS = {"aws:SecureTransport": "true", "s3:TlsVersion": "1.3"}


def policy(name: str, epoch: str = "0") -> dict[str, Any]:
    case = {"environment": "prod", "current_epoch": epoch}
    filled: dict[str, Any] = json.loads(render.expected(name, case))
    return filled


def decide(rules: dict[str, Any], bucket: str, who: str, action: str, key: str | None, more: dict[str, Any]) -> str:
    """allow, deny, or silent: then the caller's own rights decide. Ours, not AWS's."""
    context = {**TLS, "aws:PrincipalAccount": "", **({"aws:PrincipalArn": who} if who.startswith("arn:") else {})}
    context |= more
    resource = f"arn:aws:s3:::{bucket}" + ("" if key is None else f"/{key}")
    effects = {s["Effect"] for s in rules["Statement"] if matches(s, who, action, resource, context)}
    return "deny" if "Deny" in effects else "allow" if effects else "silent"


ANCHOR_BUCKET = f"psc-cell-1-prod-audit-anchors-{render.REGION}-{render.SUFFIX}"
TRAIL_BUCKET = f"psc-prod-trail-{render.REGION}-{render.SUFFIX}"
TRAIL_ARN = f"arn:aws:cloudtrail:eu-central-1:{render.MANAGEMENT}:trail/psc-organisation"
DELIVERY = {"aws:SourceArn": TRAIL_ARN, "s3:x-amz-acl": "bucket-owner-full-control"}


class AnchorsTest(unittest.TestCase):
    def decide(self, epoch: str, who: str, action: str, key: str | None, more: dict[str, Any] | None = None) -> str:
        return decide(self.rules[epoch], ANCHOR_BUCKET, who, action, key, CREATE if more is None else more)

    @classmethod
    def setUpClass(cls) -> None:
        cls.rules = {epoch: policy("anchors", epoch) for epoch in ("none", "0", "1", "9999")}

    def test_who_writes_what_in_which_epoch(self) -> None:
        every_key = [*(key for keys in ANCHORS.values() for key in keys), REPORT, *RECORDS, *ELSEWHERE]
        for epoch in self.rules:
            for who in EVERYBODY:
                may = {BATCHER: ANCHORS.get(epoch, []), RESTORE: RECORDS, VERIFIER: [REPORT]}.get(who, [])
                for key in every_key:
                    with self.subTest(epoch=epoch, who=who, key=key):
                        wanted = "allow" if key in may else "deny"
                        self.assertEqual(self.decide(epoch, who, "s3:PutObject", key), wanted)
                        # Without the create-only header, as in an overwrite or an upload in parts.
                        self.assertEqual(self.decide(epoch, who, "s3:PutObject", key, {}), "deny")

    def test_every_object_action(self) -> None:
        readers = {
            "GetObject": [BATCHER, RESTORE, VERIFIER],
            "GetObjectVersion": [RESTORE, VERIFIER],
            "GetObjectRetention": [VERIFIER],
        }
        for action in {*OBJECT_ACTIONS, "PutObjectSomethingNew"} - {"PutObject"}:
            for who in EVERYBODY:
                for key in (ANCHORS["0"][0], REPORT, "x"):
                    with self.subTest(action=action, who=who, key=key):
                        wanted = "allow" if who in readers.get(action, []) else "deny"
                        self.assertEqual(self.decide("0", who, f"s3:{action}", key), wanted)

    def test_listing(self) -> None:
        for action, allowed, silent in (
            ("ListBucket", [BATCHER, RESTORE, VERIFIER], [DEPLOYER, PLAN]),
            ("ListBucketVersions", [RESTORE, VERIFIER], [DEPLOYER, PLAN]),
            ("ListBucketMultipartUploads", [], [DEPLOYER, PLAN]),
        ):
            for who in EVERYBODY:
                wanted = "allow" if who in allowed else "silent" if who in silent else "deny"
                self.assertEqual(self.decide("0", who, f"s3:{action}", None), wanted, (action, who))

    def test_transport_and_encryption(self) -> None:
        key = ANCHORS["0"][0]
        for more, wanted in (
            ({"s3:x-amz-server-side-encryption": "AES256"}, "allow"),
            ({"s3:x-amz-server-side-encryption": "aws:kms"}, "deny"),
            ({"s3:x-amz-server-side-encryption-customer-algorithm": "AES256"}, "deny"),
            ({"s3:x-amz-storage-class": "STANDARD"}, "allow"),
            ({"s3:x-amz-storage-class": "DEEP_ARCHIVE"}, "deny"),
            ({"aws:SecureTransport": "false"}, "deny"),
            ({"s3:TlsVersion": "1.1"}, "deny"),
        ):
            self.assertEqual(self.decide("0", BATCHER, "s3:PutObject", key, CREATE | more), wanted, more)

    def test_names_agree_with_the_java_code(self) -> None:
        source = STORE.read_text(encoding="utf-8")
        parts = {}
        for name in ("UUID_RE", "CHAIN_KEY_RE", "RESTORE_KEY_RE"):
            body = re.search(rf"String {name} =(.*?);\n", source, re.S)
            if body is None:
                self.fail(name)
            text = ""
            for literal, reference in re.findall(r'"((?:[^"\\]|\\.)*)"|\b([A-Z_]+_RE)\b', body[1]):
                text += parts[reference] if reference else literal.replace("\\\\", "\\")
            parts[name] = text
        chain, record = re.compile(parts["CHAIN_KEY_RE"]), re.compile(parts["RESTORE_KEY_RE"])
        for epoch, keys in ANCHORS.items():
            for key in keys:
                found = chain.fullmatch(key)
                if found is None:
                    self.fail(key)
                self.assertEqual(int(found[2] or 0), int(epoch))
        for key in (REPORT, *RECORDS):
            self.assertIsNotNone(record.fullmatch(key), key)
        for key in ELSEWHERE:
            self.assertIsNone(chain.fullmatch(key) or record.fullmatch(key), key)
        # The other way round: the policy's patterns, filled in, are names that the code uses.
        for keys in archive.ANCHOR_KEYS.values():
            for pattern in keys:
                self.assertIsNotNone(chain.fullmatch(pattern.replace("${epoch}", "e0001").replace("?", "0")), pattern)
        self.assertIsNotNone(record.fullmatch(archive.REPORT.split("/", 1)[1].replace("?", "0")))


class TrailTest(unittest.TestCase):
    KEYS = (
        f"AWSLogs/{render.MANAGEMENT}/CloudTrail/a.json.gz",
        f"AWSLogs/{render.ORGANIZATION}/{render.CORE}/CloudTrail/eu-central-1/a.json.gz",
        f"AWSLogs/{render.ORGANIZATION}/{render.CORE}/CloudTrail-Digest/a.json.gz",
    )

    def decide(self, who: str, action: str, key: str | None, more: dict[str, Any]) -> str:
        return decide(policy("trail"), TRAIL_BUCKET, who, action, key, more)

    def test_only_our_trail_writes(self) -> None:
        for key in self.KEYS:
            self.assertEqual(self.decide(CLOUDTRAIL, "s3:PutObject", key, DELIVERY), "allow")
            for who in EVERYBODY:
                if who != CLOUDTRAIL:
                    self.assertEqual(self.decide(who, "s3:PutObject", key, CREATE), "deny", who)
        for source in (TRAIL_ARN + "-2", TRAIL_ARN.replace(render.MANAGEMENT, "9" * 12), None):
            more = {k: v for k, v in (DELIVERY | {"aws:SourceArn": source}).items() if v is not None}
            self.assertEqual(self.decide(CLOUDTRAIL, "s3:PutObject", self.KEYS[0], more), "deny")
            self.assertEqual(self.decide(CLOUDTRAIL, "s3:GetBucketAcl", None, more), "silent")
        self.assertEqual(self.decide(CLOUDTRAIL, "s3:GetBucketAcl", None, DELIVERY), "allow")
        for key in ("x", f"AWSLogs/{render.CORE}/CloudTrail/a.json.gz", "AWSLogs/o-zzzzzzzzzz/a.json.gz"):
            self.assertEqual(self.decide(CLOUDTRAIL, "s3:PutObject", key, DELIVERY), "deny", key)

    def test_every_other_action(self) -> None:
        for action in {*OBJECT_ACTIONS, "PutObjectSomethingNew"} - {"PutObject"}:
            for who in EVERYBODY:
                wanted = (
                    "allow" if who == VERIFIER and action in ("GetObject", "GetObjectRetention", "GetObjectVersion") else "deny"
                )
                self.assertEqual(self.decide(who, f"s3:{action}", self.KEYS[0], {}), wanted, (action, who))
        for action in ("ListBucket", "ListBucketVersions", "ListBucketMultipartUploads"):
            for who in EVERYBODY:
                allowed = who == VERIFIER and action != "ListBucketMultipartUploads"
                wanted = "allow" if allowed else "silent" if who in (DEPLOYER, PLAN) else "deny"
                self.assertEqual(self.decide(who, f"s3:{action}", None, {}), wanted, (action, who))


class OrganisationRuleTest(unittest.TestCase):
    def test_the_account_rules_leave_the_verifier_its_work(self) -> None:
        for name in ("platform", "log-archive"):
            for statement in json.loads((scp.DEFAULT_DIR / f"{name}.json").read_text().replace("$${", "${"))["Statement"]:
                for action in ("s3:PutObject", "s3:GetObject", "s3:GetObjectVersion", "s3:ListBucket"):
                    keys = {"aws:PrincipalArn": VERIFIER, "aws:PrincipalAccount": render.ARCHIVE}
                    self.assertFalse(matches(statement, VERIFIER, action, f"arn:aws:s3:::{ANCHOR_BUCKET}/{REPORT}", keys))


class LinterTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name) / "log-archive"
        shutil.copytree(archive.DEFAULT_DIR, self.dir)

    def test_the_repository_passes(self) -> None:
        self.assertEqual(archive.lint(self.dir), [])

    def test_every_statement_counts(self) -> None:
        for name in archive.POLICIES:
            whole = json.loads((self.dir / f"{name}-bucket.json").read_text())
            for index, statement in enumerate(whole["Statement"]):
                changes: list[dict[str, Any] | None] = [None, statement | {"Action": "s3:GetObjectAcl"}]
                changes.append({k: v for k, v in statement.items() if k != "Condition"} if "Condition" in statement else None)
                changes.append(statement | {"Condition": {"StringEquals": {"aws:PrincipalTag/x": "y"}}})
                changes.append(statement | {"Effect": "Allow" if statement["Effect"] == "Deny" else "Deny"})
                for change in changes:
                    rules = copy.deepcopy(whole)
                    rules["Statement"][index : index + 1] = [] if change is None else [change]
                    self.assertTrue(archive.check_policy(name, rules), (name, statement["Sid"], change))
            extra = {"Sid": "Extra", "Effect": "Allow", "Principal": "*", "Action": "s3:GetObject", "Resource": "*"}
            self.assertTrue(archive.check_policy(name, whole | {"Statement": [*whole["Statement"], extra]}))
            self.assertTrue(archive.check_policy(name, whole | {"Statement": whole["Statement"] * 2}))
            self.assertTrue(archive.check_policy(name, whole | {"Version": "2008-10-17"}))

    def test_policies_swapped(self) -> None:
        one, two = (self.dir / f"{name}-bucket.json" for name in ("anchors", "trail"))
        first, second = one.read_text(), two.read_text()
        one.write_text(second)
        two.write_text(first)
        self.assertTrue(archive.lint(self.dir))

    def test_files_and_manifest(self) -> None:
        path = self.dir / "manifest.json"
        manifest = json.loads(path.read_text())
        for change in ({"policies": {}}, {"anchorKeys": {"first": ["chains/*"], "later": []}}):
            path.write_text(json.dumps(manifest | change))
            self.assertTrue(archive.lint(self.dir), change)
        path.write_text(json.dumps(manifest))
        self.assertEqual(archive.lint(self.dir), [])
        (self.dir / "extra-bucket.json").write_text("{}")
        self.assertTrue(archive.lint(self.dir))

    def test_size_limit(self) -> None:
        whole = json.loads((self.dir / "trail-bucket.json").read_text())
        errors = archive.check_policy("trail", whole | {"Id": "x" * archive.MAX_BYTES})
        self.assertEqual(len(errors), 1)
        self.assertIn("AWS's limit", errors[0])


class RenderCheckTest(unittest.TestCase):
    def test_correct_rendering_passes_and_a_wrong_one_does_not(self) -> None:
        for name, cases in render.CASES.items():
            for case in cases:
                right = render.expected(name, case)
                self.assertEqual(render.problems(name, case, right), [])
                other = "trail" if name == "anchors" else "anchors"
                for wrong in (
                    right.replace(render.ARCHIVE, "9" * 12),
                    right.replace("restores/*", "*") if name == "anchors" else right.replace("AWSLogs/", ""),
                    right.replace("Deny", "Allow", 1),
                    render.expected(other, render.CASES[other][0]),
                    right + "${left}",
                    "not json",
                ):
                    self.assertTrue(render.problems(name, case, wrong), (name, case))

    def test_the_epochs_differ(self) -> None:
        texts = {json.dumps(policy("anchors", epoch)) for epoch in ("none", "0", "1", "9999")}
        self.assertEqual(len(texts), 4)


if __name__ == "__main__":
    unittest.main()
