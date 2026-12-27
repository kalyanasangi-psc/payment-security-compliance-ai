"""Self-tests for kms_policy_lint.py: the repository templates pass and seeded bad policies fail."""

from __future__ import annotations

import contextlib
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Callable

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import kms_policy_lint as lint  # noqa: E402

Mutation = Callable[[dict[str, Any]], None]


def statement(policy: dict[str, Any], sid: str) -> dict[str, Any]:
    return next(s for s in policy["Statement"] if s.get("Sid") == sid)


class KmsPolicyLintTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        self.dir = self.tmp / "kms"
        shutil.copytree(lint.DEFAULT_DIR, self.dir)

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp)

    def mutate(self, file: str, change: Mutation) -> None:
        path = self.dir / file
        data = json.loads(path.read_text())
        change(data)
        path.write_text(json.dumps(data))

    def assertFlags(self, fragment: str) -> None:
        problems = lint.lint(self.dir)
        self.assertTrue(any(fragment in p for p in problems), f"expected {fragment!r} in {problems}")

    def test_repository_templates_pass(self) -> None:
        self.assertEqual(lint.lint(lint.DEFAULT_DIR), [])

    def test_wildcard_principal(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreTraces").update(Principal={"AWS": "*"}))
        self.assertFlags("wildcard principal")

    def test_bare_star_principal(self) -> None:
        self.mutate("quarantine-key.json", lambda p: statement(p, "UploadWritesQuarantine").update(Principal="*"))
        self.assertFlags("principal must be")

    def test_account_root_principal(self) -> None:
        root = {"AWS": "arn:aws:iam::${core_account_id}:root"}
        self.mutate("cell-database-key.json", lambda p: statement(p, "KeyAdmin").update(Principal=root))
        self.assertFlags("account-root principal")

    def test_the_quarantine_keys_users_are_fixed(self) -> None:
        for role, action in (
            ("psc-scanner", "kms:GenerateDataKey"),
            ("psc-dlp-stage", "kms:GenerateDataKey"),
            ("psc-core", "kms:Decrypt"),
        ):
            with self.subTest(role=role):
                arn = "arn:aws:iam::${core_account_id}:role/" + role

                def grant(m: dict[str, Any], arn: str = arn, action: str = action) -> None:
                    key = next(k for k in m["keys"] if k["name"] == "quarantine")
                    key["grants"].append({"principal": arn, "actions": [action]})

                self.mutate("manifest.json", grant)
                self.assertFlags("the quarantine key's users are fixed")
                shutil.copy(lint.DEFAULT_DIR / "manifest.json", self.dir / "manifest.json")

    def test_missing_purpose_condition(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreEncryptedColumns").pop("Condition"))
        self.assertFlags("without a kms:EncryptionContext:purpose condition")

    def test_unknown_purpose(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "CoreTraces")["Condition"]["StringEquals"]["kms:EncryptionContext:purpose"] = ["trace", "column"]

        self.mutate("tenant-key.json", change)
        self.assertFlags("is not one value of")

    def test_purpose_without_tenant_binding(self) -> None:
        self.mutate(
            "tenant-key.json",
            lambda p: statement(p, "CoreTraces")["Condition"]["StringEquals"].pop("kms:EncryptionContext:tenant"),
        )
        self.assertFlags("not bound to kms:EncryptionContext:tenant")

    def test_evidence_object_without_via_service(self) -> None:
        self.mutate(
            "tenant-key.json", lambda p: statement(p, "CoreEvidenceObjects")["Condition"]["StringEquals"].pop("kms:ViaService")
        )
        self.assertFlags("purpose requires kms:ViaService s3")

    def test_secret_outside_the_tenant_prefix(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "CoreConnectorSecrets")["Condition"]["StringLike"]["kms:EncryptionContext:SecretARN"] = "*"

        self.mutate("tenant-key.json", change)
        self.assertFlags("SecretARN condition '*' is not")

    def test_ai_service_on_tenant_key(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "CoreTraces")["Principal"]["AWS"] = "arn:aws:iam::${core_account_id}:role/psc-ai-orchestrator"

        self.mutate("tenant-key.json", change)
        self.assertFlags("psc-ai-orchestrator must have no permission")

    def test_ai_service_as_signer(self) -> None:
        def change(m: dict[str, Any]) -> None:
            m["keys"][5]["vars"]["signer_role_arn"] = "arn:aws:iam::${core_account_id}:role/psc-ai-orchestrator"

        self.mutate("manifest.json", change)
        self.assertFlags("psc-ai-orchestrator must have no permission")

    def test_wildcard_action(self) -> None:
        self.mutate("quarantine-key.json", lambda p: statement(p, "UploadWritesQuarantine").update(Action="kms:*"))
        self.assertFlags("wildcard or non-string action")

    def test_not_action(self) -> None:
        self.mutate("quarantine-key.json", lambda p: statement(p, "UploadWritesQuarantine").update(NotAction="kms:Decrypt"))
        self.assertFlags("NotAction/NotPrincipal/NotResource")

    def test_mixed_crypto_and_admin_actions(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreTraces")["Action"].append("kms:DescribeKey"))
        self.assertFlags("separate statements")

    def test_destruction_by_a_non_destroyer(self) -> None:
        self.mutate(
            "tenant-key.json", lambda p: statement(p, "ProvisionerReadAndRotation")["Action"].append("kms:ScheduleKeyDeletion")
        )
        self.assertFlags("on a tenant key only for")

    def test_unmanageable_key(self) -> None:
        self.mutate("quarantine-key.json", lambda p: statement(p, "KeyAdmin")["Action"].remove("kms:PutKeyPolicy"))
        self.assertFlags("could not be managed")

    def test_service_key_without_via_service(self) -> None:
        self.mutate("results-quarantine-key.json", lambda p: statement(p, "CoreIngestionCrossAccountRead").pop("Condition"))
        self.assertFlags("without kms:ViaService")

    def test_create_grant_without_aws_resource_condition(self) -> None:
        self.mutate("cell-database-key.json", lambda p: statement(p, "DeployerGrantsForRds")["Condition"].pop("Bool"))
        self.assertFlags("kms:GrantIsForAWSResource")

    def test_an_action_that_the_grant_condition_would_disable(self) -> None:
        self.mutate("cell-database-key.json", lambda p: statement(p, "DeployerGrantsForRds")["Action"].append("kms:DescribeKey"))
        self.assertFlags("in a statement of kms:CreateGrant alone")

    def test_replicate_key_to_any_region(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "ProvisionerReplicatesOnlyToTheDrRegion").pop("Condition"))
        self.assertFlags("kms:ReplicateKey needs")

    def test_sign_without_pinned_algorithm(self) -> None:
        self.mutate("signing-key.json", lambda p: statement(p, "SignerSignsWithThePinnedAlgorithm").pop("Condition"))
        self.assertFlags("pinned kms:SigningAlgorithm")

    def test_sign_with_another_algorithm(self) -> None:
        def manifest(m: dict[str, Any]) -> None:
            next(k for k in m["keys"] if k["name"] == "pack-signing")["vars"]["signing_algorithm"] = "ED25519_SHA_512"

        self.mutate("manifest.json", manifest)
        self.assertFlags("pack-signing: SignerSignsWithThePinnedAlgorithm: kms:Sign needs the pinned")

    def test_signing_key_relabelled_as_service(self) -> None:
        def manifest(m: dict[str, Any]) -> None:
            next(k for k in m["keys"] if k["name"] == "pack-signing")["class"] = "service"

        self.mutate("manifest.json", manifest)
        self.assertFlags("kms:Sign only on a key of class signing")

    def test_every_key_admin_can_read_the_rotation_status(self) -> None:
        """The provider probably asks for it when it reads a key back (D-23)."""
        for spec in lint.load((self.dir / "manifest.json").read_text())["keys"]:
            if spec["class"] != "tenant":
                policy = lint.load(lint.fill((self.dir / spec["file"]).read_text(), spec.get("vars", {})))
                admin = [s for s in policy["Statement"] if "kms:PutKeyPolicy" in lint.as_list(s["Action"])]
                self.assertEqual(len(admin), 1, spec["name"])
                self.assertIn("kms:GetKeyRotationStatus", admin[0]["Action"], spec["name"])

    def test_signing_key_used_for_decrypt(self) -> None:
        self.mutate("signing-key.json", lambda p: statement(p, "SignerPublishesThePublicKey")["Action"].append("kms:Decrypt"))
        self.assertFlags("signing keys allow only")

    def test_undeclared_placeholder(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "UploadWritesQuarantine")["Principal"]["AWS"] = "arn:aws:iam::${acount_id}:role/psc-upload"

        self.mutate("quarantine-key.json", change)
        self.assertFlags("undeclared placeholder ${acount_id}")

    def test_scp_missing_a_destructive_action(self) -> None:
        self.mutate("scp-tenant-key-guard.json", lambda p: p["Statement"][0]["Action"].remove("kms:PutKeyPolicy"))
        self.assertFlags("SCP: missing the exact Deny")

    def test_scp_exempting_a_wider_principal(self) -> None:
        def change(p: dict[str, Any]) -> None:
            p["Statement"][0]["Condition"]["ArnNotLike"]["aws:PrincipalArn"] = "arn:aws:iam::*:role/*"

        self.mutate("scp-tenant-key-guard.json", change)
        self.assertFlags("SCP: missing the exact Deny")

    def test_scp_without_tag_guard(self) -> None:
        self.mutate("scp-tenant-key-guard.json", lambda p: p["Statement"].pop(3))
        self.assertFlags("SCP: missing the exact Deny of ['kms:TagResource'")

    def test_scp_without_ai_service_deny(self) -> None:
        self.mutate("scp-tenant-key-guard.json", lambda p: p["Statement"].pop(5))
        self.assertFlags("SCP: missing the exact Deny of ['kms:*']")

    def test_lower_case_action_is_still_checked(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreDescribe").update(Action="kms:decrypt"))
        self.assertFlags("without a kms:EncryptionContext:purpose condition")

    def test_upper_case_destructive_action(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreDescribe").update(Action="KMS:ScheduleKeyDeletion"))
        self.assertFlags("on a tenant key only for")

    def test_question_mark_wildcard(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreDescribe").update(Action="kms:Decryp?"))
        self.assertFlags("wildcard or non-string action")

    def test_unknown_action(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreDescribe").update(Action="kms:DecryptEverything"))
        self.assertFlags("unknown action")

    def test_action_not_in_the_allowlist(self) -> None:
        self.mutate(
            "tenant-key.json", lambda p: statement(p, "CoreDescribe").update(Action=["kms:DescribeKey", "kms:RetireGrant"])
        )
        self.assertFlags("is not allowed ['kms:RetireGrant']")

    def test_alias_change_on_a_tenant_key(self) -> None:
        self.mutate("tenant-key.json", lambda p: statement(p, "CoreDescribe").update(Action="kms:UpdateAlias"))
        self.assertFlags("on a tenant key only for")

    def test_principal_in_another_account(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "CoreTraces")["Principal"]["AWS"] = "arn:aws:iam::${testing_account_id}:role/psc-core"

        self.mutate("tenant-key.json", change)
        self.assertFlags("is not allowed")

    def test_literal_account_id(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "CoreTraces")["Principal"]["AWS"] = "arn:aws:iam::999999999999:role/psc-core"

        self.mutate("tenant-key.json", change)
        self.assertFlags("not a role ARN in a declared account variable")

    def test_manifest_cannot_make_core_a_tenant_destroyer(self) -> None:
        self.mutate("manifest.json", lambda m: m["keys"][0]["grants"][2]["actions"].append("kms:ScheduleKeyDeletion"))
        self.assertFlags("manifest grants tenant-guarded")

    def test_manifest_cannot_grant_the_ai_service(self) -> None:
        def change(m: dict[str, Any]) -> None:
            m["keys"][0]["grants"].append(
                {"principal": "arn:aws:iam::${core_account_id}:role/psc-ai-orchestrator", "actions": ["kms:Decrypt"]}
            )

        self.mutate("manifest.json", change)
        self.assertFlags("manifest grant to")

    def test_checkpoint_without_thread(self) -> None:
        self.mutate(
            "tenant-key.json", lambda p: statement(p, "CoreWrapsCheckpointDataKeysForTheAiService")["Condition"].pop("Null")
        )
        self.assertFlags("requires the thread encryption context")

    def test_sign_without_digest_message_type(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "SignerSignsWithThePinnedAlgorithm")["Condition"]["StringEquals"].pop("kms:MessageType")

        self.mutate("signing-key.json", change)
        self.assertFlags("kms:MessageType = DIGEST")

    def test_replica_without_tenant_tag(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "ProvisionerReplicatesOnlyToTheDrRegion")["Condition"]["StringEquals"].pop(
                "aws:RequestTag/psc:key-class"
            )

        self.mutate("tenant-key.json", change)
        self.assertFlags("tenant: ProvisionerReplicatesOnlyToTheDrRegion: kms:ReplicateKey needs")

    def test_replica_evidence_grant_must_go_through_dr_region_s3(self) -> None:
        def change(p: dict[str, Any]) -> None:
            statement(p, "CoreEvidenceObjects")["Condition"]["StringEquals"]["kms:ViaService"] = "s3.eu-west-1.amazonaws.com"

        self.mutate("tenant-key.json", change)
        self.assertFlags("tenant-replica: CoreEvidenceObjects: purpose requires kms:ViaService s3.${dr_region}")

    def test_unsafe_variable_value(self) -> None:
        self.mutate("manifest.json", lambda m: m["keys"][5]["vars"].update(signing_algorithm='x", "Effect": "Allow'))
        self.assertFlags("unsafe variable values")

    def test_duplicate_json_keys(self) -> None:
        path = self.dir / "quarantine-key.json"
        path.write_text(
            path.read_text().replace('"Version": "2012-10-17",', '"Version": "2012-10-17", "Version": "2008-10-17",', 1)
        )
        self.assertFlags("duplicate JSON keys")

    def test_unknown_effect(self) -> None:
        self.mutate("quarantine-key.json", lambda p: statement(p, "UploadWritesQuarantine").update(Effect="allow"))
        self.assertFlags("neither Allow nor Deny")

    def test_scp_extra_condition_key_voids_the_guard(self) -> None:
        self.mutate(
            "scp-tenant-key-guard.json",
            lambda p: p["Statement"][0]["Condition"]["StringEquals"].update({"aws:RequestedRegion": "nowhere"}),
        )
        self.assertFlags("SCP: missing the exact Deny")

    def test_scp_extra_condition_on_the_ai_deny(self) -> None:
        def change(p: dict[str, Any]) -> None:
            p["Statement"][5]["Condition"]["ArnNotLike"] = {"aws:PrincipalArn": "arn:aws:iam::*:role/*"}

        self.mutate("scp-tenant-key-guard.json", change)
        self.assertFlags("SCP: missing the exact Deny of ['kms:*']")

    def test_scp_exemption_in_any_account(self) -> None:
        def change(p: dict[str, Any]) -> None:
            p["Statement"][0]["Condition"]["ArnNotLike"]["aws:PrincipalArn"] = "arn:aws:iam::*:role/psc-tenant-offboarding"

        self.mutate("scp-tenant-key-guard.json", change)
        self.assertFlags("SCP: missing the exact Deny")

    def test_scp_replicate_anywhere(self) -> None:
        self.mutate("scp-tenant-key-guard.json", lambda p: p["Statement"].pop(1))
        self.assertFlags("SCP: missing the exact Deny of ['kms:ReplicateKey']")

    def test_non_tenant_destruction_by_a_non_admin(self) -> None:
        def manifest(m: dict[str, Any]) -> None:
            m["keys"][3]["grants"][1]["actions"].append("kms:ScheduleKeyDeletion")

        self.mutate("manifest.json", manifest)
        self.mutate(
            "quarantine-key.json", lambda p: statement(p, "UploadWritesQuarantine").update(Action="kms:ScheduleKeyDeletion")
        )
        problems = lint.lint(self.dir)
        self.assertTrue(any("not a psc-key-admin" in p for p in problems), problems)
        self.assertTrue(any("only for a psc-key-admin role" in p for p in problems), problems)

    def test_dlp_stage_outside_its_purpose(self) -> None:
        def change(p: dict[str, Any]) -> None:
            stmt = statement(p, "DlpStageEncryptsEvidenceObjects")
            stmt["Condition"]["StringEquals"]["kms:EncryptionContext:purpose"] = "column"
            stmt["Condition"]["StringEquals"].pop("kms:ViaService")

        self.mutate("tenant-key.json", change)
        self.assertFlags("psc-dlp-stage may not use purpose 'column'")

    def test_scp_crypto_allowlist_with_extra_condition(self) -> None:
        self.mutate(
            "scp-tenant-key-guard.json", lambda p: p["Statement"][4]["Condition"].update(Bool={"aws:ViaAWSService": "false"})
        )
        self.assertFlags("SCP: missing the exact Deny of ['kms:Decrypt'")

    def test_scp_crypto_allowlist_with_extra_exempt_role(self) -> None:
        def change(p: dict[str, Any]) -> None:
            p["Statement"][4]["Condition"]["ArnNotLike"]["aws:PrincipalArn"].append(
                "arn:aws:iam::${core_account_id}:role/psc-other"
            )

        self.mutate("scp-tenant-key-guard.json", change)
        self.assertFlags("SCP: missing the exact Deny of ['kms:Decrypt'")

    def test_scp_version(self) -> None:
        self.mutate("scp-tenant-key-guard.json", lambda p: p.update(Version="2008-10-17"))
        self.assertFlags("SCP: Version must be")

    def test_cli_exit_codes(self) -> None:
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(lint.main(["lint", str(self.dir)]), 0)
            self.mutate("tenant-key.json", lambda p: statement(p, "CoreTraces").update(Principal={"AWS": "*"}))
            self.assertEqual(lint.main(["lint", str(self.dir)]), 1)


if __name__ == "__main__":
    unittest.main()
