"""Tests for the linter of the CI account's SCP and its render check (standard library only; run with python3 -I)."""

from __future__ import annotations

import copy
import json
import shutil
import sys
import tempfile
import unittest
from collections.abc import Callable
from fnmatch import fnmatchcase
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import scp_policy_lint as scp  # noqa: E402
import scp_render_check as render  # noqa: E402

ACCOUNT = "arn:aws:iam::" + "3" * 12
ROLE = ACCOUNT + ":role/"
PUSHER, SIGNER = ROLE + "psc-ci-image-pusher", ROLE + "psc-ci-image-signer"
DEPLOYER, KEY_ADMIN = ROLE + "psc-iac-deployer", ROLE + "psc-key-admin"
MANAGEMENT = ROLE + "OrganizationAccountAccessRole"
OTHERS = [ROLE + "Admin", ROLE + "psc-ci-image-pusher-2", ACCOUNT + ":root", ACCOUNT + ":user/somebody", KEY_ADMIN]
EVERYBODY = [PUSHER, SIGNER, DEPLOYER, MANAGEMENT, *OTHERS]

# Every action of AWS's service authorization reference for private ECR, read on 2026-12-26, by who may use it.
READ = """BatchCheckLayerAvailability BatchGetImage BatchGetRepositoryScanningConfiguration DescribeImageReplicationStatus
DescribeImageScanFindings DescribeImageSigningStatus DescribeImages DescribePullThroughCacheRules DescribeRegistry
DescribeReplicationBackfillResults DescribeRepositories DescribeRepositoryCreationTemplates GetAccountSetting
GetAuthorizationToken GetDownloadUrlForLayer GetImageCopyStatus GetLifecyclePolicy GetLifecyclePolicyPreview GetRegistryPolicy
GetRegistryScanningConfiguration GetRepositoryPolicy GetSigningConfiguration ListImages ListPullTimeUpdateExclusions
ListReplicationBackfills ListTagsForResource ValidatePullThroughCacheRule""".split()
PUSH = "CompleteLayerUpload InitiateLayerUpload PutImage UploadLayerPart".split()
ADMINISTRATION = """BatchDeleteImage CreateRepository DeleteLifecyclePolicy DeletePullThroughCacheRule DeleteRegistryPolicy
DeleteRepository DeleteRepositoryCreationTemplate DeleteRepositoryPolicy DeleteSigningConfiguration
DeregisterPullTimeUpdateExclusion PutImageScanningConfiguration PutImageTagMutability PutLifecyclePolicy
PutRegistryScanningConfiguration PutReplicationConfiguration RegisterPullTimeUpdateExclusion SetRepositoryPolicy
StartImageScan StartLifecyclePolicyPreview StartReplicationBackfill StopReplicationBackfill TagResource UntagResource
UpdateImageStorageClass""".split()
NOBODY = """BatchImportUpstreamImage CreatePullThroughCacheRule CreateRepositoryCreationTemplate PutAccountSetting
PutRegistryPolicy PutSigningConfiguration ReplicateImage ReplicateImageDelete UpdatePullThroughCacheRule
UpdateRepositoryCreationTemplate""".split()


def filled() -> str:
    text = (scp.DEFAULT_DIR / scp.FILE).read_text()
    return text.replace("${ci_account_id}", "3" * 12).replace("${registry_regions}", 'eu-central-1", "eu-west-1')


def denied(who: str, action: str, region: str = "eu-west-1", resource: str = "*") -> bool:
    """Whether the policy denies the call. Ours, not AWS's, and only for the operators this policy uses."""
    context = {"aws:PrincipalArn": who, "aws:RequestedRegion": region}
    for statement in json.loads(filled())["Statement"]:
        if statement["Effect"] != "Deny" or set(statement) - {"Sid", "Effect", "Action", "Resource", "Condition"}:
            raise ValueError("the evaluator does not know this statement")
        actions, resources = scp.kms.as_list(statement["Action"]), scp.kms.as_list(statement["Resource"])
        applies = any(fnmatchcase(action.lower(), a.lower()) for a in actions) and ("*" in resources or resource in resources)
        for operator, keys in statement.get("Condition", {}).items():
            if operator not in ("ArnNotEquals", "StringNotEquals"):
                raise ValueError("the evaluator does not know this operator")
            applies = applies and all(context[key] not in scp.kms.as_list(values) for key, values in keys.items())
        if applies:
            return True
    return False


class DecisionTableTest(unittest.TestCase):
    def check(self, action: str, allowed: list[str], **where: str) -> None:
        for who in EVERYBODY:
            with self.subTest(action=action, who=who):
                self.assertEqual(denied(who, action, **where), who not in allowed)

    def test_every_ecr_action_in_the_registrys_regions(self) -> None:
        self.assertEqual(len({*READ, *PUSH, *ADMINISTRATION, *NOBODY}), 27 + 4 + 24 + 10)
        for region in ("eu-central-1", "eu-west-1"):
            for actions, allowed in (
                (READ, EVERYBODY),
                (PUSH, [PUSHER, SIGNER]),
                (ADMINISTRATION, [DEPLOYER]),
                (NOBODY, []),
            ):
                for action in actions:
                    self.check(f"ecr:{action}", allowed, region=region)

    def test_no_ecr_elsewhere_and_no_public_registry(self) -> None:
        for action in (*READ, *PUSH, *ADMINISTRATION, *NOBODY):
            self.check(f"ecr:{action}", [], region="us-east-1")
        for action in ("CreateRepository", "PutImage", "SetRepositoryPolicy"):
            self.check(f"ecr-public:{action}", [])

    def test_calls_that_aws_may_add(self) -> None:
        for action in ("ecr:PutSomethingNew", "ecr:CreateSomethingNew", "ecr:UpdateSomethingNew"):
            for who in OTHERS:
                self.assertTrue(denied(who, action))

    def test_guarded_roles(self) -> None:
        changes = """AttachRolePolicy CreateRole DeleteRole DeleteRolePermissionsBoundary DeleteRolePolicy DetachRolePolicy
        PassRole PutRolePermissionsBoundary PutRolePolicy TagRole UntagRole UpdateAssumeRolePolicy UpdateRole
        UpdateRoleDescription""".split()
        for action in changes:
            for role in (PUSHER, SIGNER, DEPLOYER, KEY_ADMIN, MANAGEMENT):
                self.check(f"iam:{action}", [MANAGEMENT], resource=role)
            self.check(f"iam:{action}", EVERYBODY, resource=ROLE + "another")
        self.check("iam:GetRole", EVERYBODY, resource=PUSHER)

    def test_nobody_inside_takes_a_guarded_role(self) -> None:
        for role in (PUSHER, SIGNER, DEPLOYER, KEY_ADMIN, MANAGEMENT):
            self.check("sts:AssumeRole", [], resource=role)
        self.check("sts:AssumeRole", EVERYBODY, resource=ROLE + "another")

    def test_sign_in_providers(self) -> None:
        for action in """AddClientIDToOpenIDConnectProvider CreateOpenIDConnectProvider DeleteOpenIDConnectProvider
        RemoveClientIDFromOpenIDConnectProvider TagOpenIDConnectProvider UntagOpenIDConnectProvider
        UpdateOpenIDConnectProvider UpdateOpenIDConnectProviderThumbprint CreateSAMLProvider DeleteSAMLProvider
        TagSAMLProvider UntagSAMLProvider UpdateSAMLProvider""".split():
            self.check(f"iam:{action}", [MANAGEMENT])
        for action in ("GetOpenIDConnectProvider", "ListSAMLProviders"):
            self.check(f"iam:{action}", EVERYBODY)

    def test_the_rest(self) -> None:
        self.check("organizations:LeaveOrganization", [])
        for action in ("organizations:DescribeOrganization", "s3:PutObject", "kms:Sign", "sts:GetCallerIdentity"):
            self.check(action, EVERYBODY, region="us-east-1")


class ScpPolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory())) / "scp"
        shutil.copytree(scp.DEFAULT_DIR, self.dir)

    def edit(self, name: str, change: Callable[[Any], None]) -> None:
        path = self.dir / name
        document = json.loads(path.read_text())
        change(document)
        path.write_text(json.dumps(document))

    def assert_problem(self, message: str) -> None:
        errors = scp.lint(self.dir)
        self.assertTrue(any(message in e for e in errors), errors)

    def test_the_reviewed_policy_passes(self) -> None:
        self.assertEqual(scp.lint(scp.DEFAULT_DIR), [])

    def test_every_statement_is_required_and_exact(self) -> None:
        path = self.dir / scp.FILE
        original = json.loads(path.read_text())
        self.assertEqual(len(original["Statement"]), 9)
        for i, statement in enumerate(original["Statement"]):
            sid = statement["Sid"]
            for change in (
                lambda s: s.setdefault("Condition", {}).update(StringLike={"aws:PrincipalTag/x": "y"}),
                lambda s: s.update(Effect="Allow"),
                lambda s: s.update(Action=scp.kms.as_list(s["Action"])[1:]),
                lambda s: s.update(Resource="arn:aws:ecr:*"),
            ):
                changed = copy.deepcopy(original)
                change(changed["Statement"][i])
                path.write_text(json.dumps(changed))
                self.assert_problem(f"{sid}: not one of the exact statements")
            removed = copy.deepcopy(original)
            del removed["Statement"][i]
            path.write_text(json.dumps(removed))
            self.assert_problem(f"missing statement {sid}")

    def test_another_excepted_role(self) -> None:
        def add(policy: Any) -> None:
            policy["Statement"][5]["Condition"]["ArnNotEquals"]["aws:PrincipalArn"] = [scp.MANAGEMENT, scp.ecr.DEPLOYER]

        self.edit(scp.FILE, add)
        self.assert_problem("GuardedRolesOnlyByManagement: not one of the exact")

    def test_extra_statement_and_size(self) -> None:
        self.edit(scp.FILE, lambda p: p["Statement"].append(scp.deny("Extra", ["s3:*"] * 2000)))
        self.assert_problem("Extra: not one of the exact")
        self.assert_problem("more than AWS's limit")

    def test_stars_only_at_the_end(self) -> None:
        for statement in scp.expected():
            for action in scp.kms.as_list(statement["Action"]):
                self.assertNotRegex(action, r"[*?].")

    def test_manifest_placeholders_and_files(self) -> None:
        for change, message in (
            ({"policies": {"ci-account": "other.json"}}, "policies must name only"),
            ({"deploymentVariables": []}, "deploymentVariables must be"),
        ):
            original = (self.dir / "manifest.json").read_text()
            self.edit("manifest.json", lambda m, c=change: m.update(c))
            self.assert_problem(message)
            (self.dir / "manifest.json").write_text(original)
        path = self.dir / scp.FILE
        text = path.read_text()
        path.write_text(text.replace("${ci_account_id}", "${core_account_id}"))
        self.assert_problem("undeclared placeholder ${core_account_id}")
        path.write_text(text.replace('"Version"', '"Version": "2012-10-17", "Version"', 1))
        self.assert_problem("duplicate JSON keys")
        path.write_text(text)
        (self.dir / "other.json").write_text("{}")
        self.assert_problem("the files must be")


class ScpRenderCheckTest(unittest.TestCase):
    def test_rendering(self) -> None:
        text = json.dumps(json.loads(filled()))
        self.assertEqual(render.problems(text), [])
        for old, new in (("3" * 12, "4" * 12), ("eu-west-1", "us-east-1"), ("3" * 12, "${ci_account_id}"), ("Deny", "Allow")):
            self.assertTrue(render.problems(text.replace(old, new)))
        self.assertIn("limit", render.problems(text + " " * scp.MAX_LENGTH)[0])


if __name__ == "__main__":
    unittest.main()
