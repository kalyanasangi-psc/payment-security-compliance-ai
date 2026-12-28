"""Tests for the linter of the organisation rules and its render check (standard library only; run with python3 -I)."""

from __future__ import annotations

import copy
import json
import shutil
import sys
import tempfile
import unittest
from collections.abc import Callable, Iterable
from fnmatch import fnmatchcase
from pathlib import Path
from typing import Any

sys.path[:0] = [str(Path(__file__).resolve().parents[1]), str(Path(__file__).resolve().parent)]

import scp_policy_lint as scp  # noqa: E402
import scp_render_check as render  # noqa: E402
from policy_evaluator import matches  # noqa: E402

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


# What AWS lists, so that a misspelt action or one that AWS adds later is noticed.
AWS: dict[str, Any] = json.loads((Path(__file__).parent / "data" / "aws_actions.json").read_text())
ACTIONS: dict[str, list[str]] = AWS["actions"]
SECURITY = "7" * 12
GUARD = scp.kms.DEFAULT_DIR / "scp-tenant-key-guard.json"


def filled(name: str) -> str:
    text = GUARD.read_text() if name == "tenant-keys" else (scp.DEFAULT_DIR / f"{name}.json").read_text()
    values = {"ci_account_id": "3" * 12, "core_account_id": "1" * 12, "security_account_id": SECURITY, "dr_region": "eu-west-1"}
    for placeholder, value in values.items():
        text = text.replace(f"${{{placeholder}}}", value)
    return text.replace("${registry_regions}", 'eu-central-1", "eu-west-1').replace("$${", "${")


def denied(names: Iterable[str], who: str, action: str, resource: str = "*", **context: Any) -> bool:
    """Whether one of the policies denies the call. Ours, not AWS's."""
    keys = {"aws:PrincipalArn": who, "aws:RequestedRegion": "eu-west-1"}
    keys |= {"aws:PrincipalAccount": who.split(":")[4]}
    if resource.startswith("arn:"):
        keys["aws:ResourceAccount"] = resource.split(":")[4]
    keys |= context.pop("keys", {})
    if context:
        raise ValueError("unknown argument")
    for name in names:
        for statement in json.loads(filled(name))["Statement"]:
            if statement["Effect"] != "Deny" or set(statement) - {"Sid", "Effect", "Action", "Resource", "Condition"}:
                raise ValueError("an SCP of ours only denies")
            if matches(statement, who, action, resource, keys):
                return True
    return False


class CiAccountTest(unittest.TestCase):
    def check(self, action: str, allowed: list[str], **where: str) -> None:
        for who in EVERYBODY:
            with self.subTest(action=action, who=who):
                region = {"aws:RequestedRegion": where.get("region", "eu-west-1")}
                resource = where.get("resource", "*")
                self.assertEqual(denied(["ci-account"], who, action, resource, keys=region), who not in allowed)

    def test_every_ecr_action_in_the_registrys_regions(self) -> None:
        self.assertEqual(sorted([*READ, *PUSH, *ADMINISTRATION, *NOBODY]), ACTIONS["ecr"])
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
                self.assertTrue(denied(["ci-account"], who, action))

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


CORE = "arn:aws:iam::" + "1" * 12
CORE_ROLES = {
    name: f"{CORE}:role/{role}"
    for name, role in {
        "management": "OrganizationAccountAccessRole",
        "deployer": "psc-iac-deployer",
        "key_admin": "psc-key-admin",
        "pack_signing": "psc-pack-signing-service",
        "offboarding": "psc-tenant-offboarding",
        "provisioner": "psc-tenant-key-provisioner",
        "core": "psc-core",
        "dlp": "psc-dlp-stage",
        "backup": "psc-backup-lifecycle",
        "batcher": "psc-audit-batcher",
        "restore": "psc-audit-restore",
        "setup": "psc-database-setup",
        "verifier": "psc-audit-verifier",
        "ai": "psc-ai-orchestrator",
        "admin": "Admin",
        "path": "x/psc-iac-deployer",
        "longer": "psc-iac-deployer-2",
    }.items()
} | {"root": f"{CORE}:root", "user": f"{CORE}:user/psc-iac-deployer"}
KIND = {"core": ["platform", "core-account", "tenant-keys"], "other": ["platform"], "archive": ["platform", "log-archive"]}

# Written out here, not taken from the linter. What is in neither list stays open to everybody.
MANAGEMENT_ONLY = {
    "logs": "DeleteLogGroup DeleteLogStream",
    "ec2": "DeleteFlowLogs",
    "route53resolver": "DeleteResolverQueryLogConfig DisassociateResolverQueryLogConfig",
    "access-analyzer": "DeleteAnalyzer DeleteServiceLinkedAnalyzer",
    "cloudtrail": "DeleteEventDataStore DeleteTrail StopEventDataStoreIngestion StopLogging",
    "config": """DeleteConfigRule DeleteConfigurationRecorder DeleteConformancePack DeleteDeliveryChannel DeleteEvaluationResults
    DeleteOrganizationConfigRule DeleteOrganizationConformancePack DeleteServiceLinkedConfigurationRecorder
    DisassociateResourceTypes StopConfigurationRecorder""",
    "guardduty": """DeleteDetector DeleteMalwareProtectionPlan DeleteMembers DeletePublishingDestination
    DisableOrganizationAdminAccount DisassociateFromAdministratorAccount DisassociateFromMasterAccount DisassociateMembers
    StopMonitoringMembers""",
    "securityhub": """BatchDisableStandards DeleteMembers DisableImportFindingsForProduct DisableOrganizationAdminAccount
    DisableSecurityHub DisableSecurityHubFeatureV2 DisableSecurityHubV2 DisassociateFromAdministratorAccount
    DisassociateFromMasterAccount DisassociateMembers""",
}
DEPLOYER_TOO = {
    "logs": """AssociateKmsKey AssociateSourceToS3TableIntegration CreateDelivery CreateExportTask CreateLogDelivery
    CreateScheduledQuery IntegrateWithDataset IntegrateWithS3Table Link PutBearerTokenAuthentication PutIntegration
    UpdateScheduledQuery DeleteAccountPolicy DeleteDataProtectionPolicy DeleteDelivery
    DeleteDeliveryDestination DeleteDeliveryDestinationPolicy
    DeleteDeliverySource DeleteDestination DeleteLogDelivery DeleteMetricFilter DeletePipelineRule DeleteResourcePolicy
    DeleteRetentionPolicy DeleteSubscriptionFilter DeleteTransformer DisassociateKmsKey
    DisassociateSourceFromS3TableIntegration PutAccountPolicy PutDataProtectionPolicy PutDeliveryDestination
    PutDeliveryDestinationPolicy PutDeliverySource PutDestination PutDestinationPolicy PutLogGroupDeletionProtection
    PutMetricFilter PutPipelineRule PutResourcePolicy PutRetentionPolicy PutStorageTierPolicy PutSubscriptionFilter
    PutTransformer UpdateDeliveryConfiguration UpdateLogDelivery""",
    "ec2": "",
    "route53resolver": "PutResolverQueryLogConfigPolicy",
    "access-analyzer": "ApplyArchiveRule CreateArchiveRule DeleteArchiveRule UpdateAnalyzer UpdateArchiveRule",
    "cloudtrail": """DeleteResourcePolicy PutEventConfiguration PutEventSelectors PutInsightSelectors PutResourcePolicy
    UpdateEventDataStore UpdateTrail""",
    "config": """DeleteAggregationAuthorization DeleteConfigurationAggregator DeleteRemediationConfiguration
    PutConfigurationAggregator PutRemediationConfigurations PutRemediationExceptions
    DeleteRetentionConfiguration PutConfigRule PutConfigurationRecorder PutConformancePack
    PutDeliveryChannel
    PutOrganizationConfigRule PutOrganizationConformancePack PutRetentionConfiguration""",
    "guardduty": """CreateFilter CreateIPSet CreatePublishingDestination CreateTrustedEntitySet
    DeleteCustomDetectionRuleAssociation
    DeleteCustomDetectionRuleOrgConfiguration DeleteFilter DeleteIPSet DeleteThreatEntitySet DeleteThreatIntelSet
    DeleteTrustedEntitySet UpdateCustomDetectionRuleAssociation UpdateCustomDetectionRuleOrgConfiguration UpdateDetector
    UpdateFilter UpdateIPSet UpdateMalwareProtectionPlan UpdateMalwareScanSettings UpdateMemberDetectors
    UpdateOrganizationConfiguration UpdatePublishingDestination UpdateThreatEntitySet UpdateThreatIntelSet
    UpdateTrustedEntitySet""",
    "securityhub": """CreateConfigurationPolicy PutCSPMOrganizationsImportStatus StartConfigurationPolicyAssociation
    BatchDeleteAutomationRules BatchUpdateStandardsControlAssociations
    DeleteAggregatorV2 DeleteAutomationRuleV2 DeleteConfigurationPolicy
    DeleteFindingAggregator EnableSecurityHub EnableSecurityHubV2
    StartConfigurationPolicyDisassociation UpdateAggregatorV2
    UpdateConfigurationPolicy UpdateFindingAggregator UpdateOrganizationConfiguration UpdateSecurityControl
    UpdateSecurityHubConfiguration UpdateSecurityHubV2 UpdateStandardsControl""",
}
ROLE_CHANGES = """AttachRolePolicy CreateRole DeleteRole DeleteRolePermissionsBoundary DeleteRolePolicy DetachRolePolicy PassRole
PutRolePermissionsBoundary PutRolePolicy TagRole UntagRole UpdateAssumeRolePolicy UpdateRole UpdateRoleDescription""".split()
BACKUP_DELETION = """backup:DeleteBackupVault backup:DeleteBackupVaultLockConfiguration backup:DeleteRecoveryPoint
backup:DisassociateRecoveryPoint backup:DisassociateRecoveryPointFromParent backup:DisassociateBackupVaultMpaApprovalTeam
backup:UpdateRecoveryPointLifecycle rds:DeleteDBClusterAutomatedBackup rds:DeleteDBClusterGroupAutomatedBackup
rds:DeleteDBClusterGroupSnapshot rds:DeleteDBClusterSnapshot rds:DeleteDBInstanceAutomatedBackup rds:DeleteDBSnapshot
rds:StopDBInstanceAutomatedBackupsReplication""".split()
BACKUP_SHARING = """backup:CreateBackupAccessPoint rds:CreateIntegration
backup:AssociateBackupVaultMpaApprovalTeam backup:PutBackupVaultSharingPolicy
    rds:ModifyDBClusterSnapshotAttribute rds:ModifyDBSnapshotAttribute
rds:StartExportTask""".split()

BACKUP_SETTINGS = """backup:StopBackupJob rds:CreateBlueGreenDeployment rds:SwitchoverBlueGreenDeployment
rds:RemoveFromGlobalCluster rds:ModifyDBParameterGroup rds:ModifyDBClusterParameterGroup rds:ResetDBParameterGroup
rds:ResetDBClusterParameterGroup
backup:DeleteBackupPlan backup:DeleteBackupSelection backup:DeleteBackupVaultAccessPolicy
backup:PutBackupVaultAccessPolicy backup:PutBackupVaultLockConfiguration backup:UpdateBackupPlan
backup:UpdateRegionSettings rds:DeleteDBCluster rds:DeleteDBClusterGroup rds:DeleteDBInstance rds:DeleteGlobalCluster
rds:ModifyDBCluster rds:ModifyDBClusterGroup rds:ModifyDBInstance rds:ModifyGlobalCluster""".split()
PROVIDER_CHANGES = """AddClientIDToOpenIDConnectProvider CreateOpenIDConnectProvider CreateSAMLProvider
DeleteOpenIDConnectProvider DeleteSAMLProvider RemoveClientIDFromOpenIDConnectProvider TagOpenIDConnectProvider
TagSAMLProvider UntagOpenIDConnectProvider UntagSAMLProvider UpdateOpenIDConnectProvider
UpdateOpenIDConnectProviderThumbprint
UpdateSAMLProvider""".split()
ARCHIVE_DELETION = """BypassGovernanceRetention DeleteBucket DeleteObject DeleteObjectAnnotation DeleteObjectTagging
DeleteObjectVersion DeleteObjectVersionAnnotation DeleteObjectVersionTagging ReplicateDelete UpdateObjectEncryption""".split()
ARCHIVE_SETTINGS = """DeleteBucketPolicy PauseReplication PutAccountPublicAccessBlock PutBucketAbac PutBucketAcl
PutBucketLogging PutBucketObjectLockConfiguration PutBucketOwnershipControls PutBucketPolicy PutBucketPublicAccessBlock
PutBucketVersioning PutEncryptionConfiguration PutLifecycleConfiguration PutObjectLegalHold PutObjectRetention
PutReplicationConfiguration
CreateBucketMetadataTableConfiguration PutAnalyticsConfiguration PutBucketCORS PutBucketDefaultStorageClass
PutBucketNotification PutBucketRequestPayment PutBucketWebsite PutIntelligentTieringConfiguration
PutInventoryConfiguration PutMetricsConfiguration PutStorageLensConfiguration
UpdateBucketMetadataAnnotationTableConfiguration UpdateBucketMetadataInventoryTableConfiguration
UpdateBucketMetadataJournalTableConfiguration""".split()
ARCHIVE_KEYS = ["DeleteImportedKeyMaterial", "DisableKey", "PutKeyPolicy", "ScheduleKeyDeletion"]
NEVER = {
    "guardduty": {
        "AcceptAdministratorInvitation",
        "AcceptInvitation",
        "CreateInvestigation",
        "CreateMalwareProtectionPlan",
        "SendObjectMalwareScan",
        "StartMalwareScan",
    },
    "securityhub": {"AcceptAdministratorInvitation", "AcceptInvitation", "EnableSecurityHubFeatureV2"},
}
# Closed in every account but the security account.
FINDINGS = {
    *("BatchUpdateFindings", "UpdateFindings"),
    *("BatchUpdateAutomationRules", "CreateAutomationRule", "CreateAutomationRuleV2", "UpdateAutomationRuleV2"),
}
BEDROCK_KEEPING = """PutAccountDataRetentionStorage PutModelInvocationLoggingConfiguration
PutOrganizationDataRetentionStorage PutProjectDataRetentionStorage""".split()
RETENTION_MODE = ["CreateProject", "PutAccountDataRetention", "UpdateProject"]


class PlatformAccountsTest(unittest.TestCase):
    """What the rules mean together, for the accounts they are attached to."""

    def check(self, kinds: Iterable[str], action: str, allowed: Iterable[str], resource: str = "*", **keys: Any) -> None:
        for kind in kinds:
            for name, who in CORE_ROLES.items():
                with self.subTest(kind=kind, action=action, who=name, resource=resource, keys=keys):
                    self.assertEqual(denied(KIND[kind], who, action, resource, keys=keys), name not in allowed)

    def test_logs_and_detection(self) -> None:
        for service, text in MANAGEMENT_ONLY.items():
            managed, deployed = set(text.split()), set(DEPLOYER_TOO[service].split())
            self.assertEqual((managed | deployed) - set(ACTIONS[service]), set())
            for action in ACTIONS[service]:
                allowed = ["management"] if action in managed else CORE_ROLES
                if action in NEVER.get(service, ()) or (service == "securityhub" and action in FINDINGS):
                    allowed = []
                self.check(KIND, f"{service}:{action}", ["management", "deployer"] if action in deployed else allowed)

    def test_findings_are_changed_in_the_security_account(self) -> None:
        for name, who in CORE_ROLES.items():
            inside = who.replace("1" * 12, SECURITY)
            for action in (*sorted(FINDINGS), "EnableSecurityHubV2", *sorted(NEVER["securityhub"])):
                allowed: Iterable[str] = CORE_ROLES if action == "BatchUpdateFindings" else ("deployer", "management")
                if action in NEVER["securityhub"]:
                    allowed = ()
                with self.subTest(who=name, action=action):
                    self.assertEqual(denied(KIND["other"], inside, f"securityhub:{action}"), name not in allowed)

    def test_bedrock_keeps_nothing(self) -> None:
        for service in ("bedrock", "bedrock-mantle"):
            for action in set(ACTIONS[service]) - set(RETENTION_MODE):
                self.check(
                    ["core"], f"{service}:{action}", [] if service == "bedrock" and action in BEDROCK_KEEPING else CORE_ROLES
                )
            key = f"{service}:DataRetentionMode"
            for action in RETENTION_MODE:
                self.check(KIND, f"{service}:{action}", [])
                self.check(KIND, f"{service}:{action}", CORE_ROLES, **{key: "none"})
                for mode in ("default", "aws_review", "provider_data_share", "inherit"):
                    self.check(KIND, f"{service}:{action}", [], **{key: mode})
        for action in ("bedrock:DeleteModelInvocationLoggingConfiguration", "bedrock:InvokeModel"):
            self.check(KIND, action, CORE_ROLES)

    def test_guarded_roles(self) -> None:
        by_management = ["deployer", "key_admin", "pack_signing", "management"]
        for change in ROLE_CHANGES:
            self.assertIn(change, ACTIONS["iam"])
            for role in by_management:
                self.check(KIND, f"iam:{change}", ["management"], CORE_ROLES[role])
            for role in ("offboarding", "provisioner", "backup"):
                self.check(["core"], f"iam:{change}", ["management"], CORE_ROLES[role])
            for role in ("core", "dlp", "batcher", "restore", "setup"):
                self.check(["core"], f"iam:{change}", ["management", "deployer"], CORE_ROLES[role])
            self.check(["archive"], f"iam:{change}", ["management", "deployer"], CORE_ROLES["verifier"])
            self.check(KIND, f"iam:{change}", CORE_ROLES, CORE_ROLES["admin"])
        for role in by_management:
            self.check(KIND, "sts:AssumeRole", [], CORE_ROLES[role])
        self.check(["archive"], "sts:AssumeRole", [], CORE_ROLES["verifier"])
        for role in ("offboarding", "provisioner", "backup", "core", "dlp", "batcher", "restore", "setup"):
            self.check(["core"], "sts:AssumeRole", [], CORE_ROLES[role])
        self.check(KIND, "sts:AssumeRole", CORE_ROLES, CORE_ROLES["admin"])
        for service in ("account", "organizations"):
            for action in ACTIONS[service]:
                closing = f"{service}:{action}" in ("account:CloseAccount", "organizations:LeaveOrganization")
                allowed = ["management"] if action in ("DisableRegion", "EnableRegion") else CORE_ROLES
                self.check(KIND, f"{service}:{action}", [] if closing else allowed)
        for action in PROVIDER_CHANGES:
            self.check(KIND, f"iam:{action}", ["management"])

    def test_taking_roles_across_accounts(self) -> None:
        """The rules cover the caller's own account. The trust policy decides about callers from other accounts."""
        jenkins = f"arn:aws:iam::{'3' * 12}:role/jenkins"
        for name in ("deployer", "key_admin", "pack_signing", "management", "core", "offboarding", "backup"):
            self.assertFalse(denied(["platform", "ci-account"], jenkins, "sts:AssumeRole", CORE_ROLES[name]), name)
            other = CORE_ROLES[name].replace("1" * 12, "2" * 12)
            self.check(["core"], "sts:AssumeRole", CORE_ROLES, other)
            # Without the key it is not known whose role it is.
            self.check(["core"], "sts:AssumeRole", [], CORE_ROLES[name], **{"aws:ResourceAccount": None})

    def test_backups(self) -> None:
        for service in ("backup", "rds"):
            for name in ACTIONS[service]:
                action = f"{service}:{name}"
                allowed: Iterable[str] = CORE_ROLES
                if action in BACKUP_DELETION:
                    allowed = ["backup"]
                elif action in BACKUP_SHARING:
                    allowed = []
                elif action in BACKUP_SETTINGS:
                    allowed = ["deployer", "management"]
                self.check(["core"], action, allowed)
                self.check(["other"], action, CORE_ROLES)

    def test_database_login(self) -> None:
        """Without a password, so nobody but the batcher, whatever the database and its user."""
        for user in ("psc_audit", "psc_master"):
            database = f"arn:aws:rds-db:eu-central-1:{'1' * 12}:dbuser:db-ABCDEFGHIJKL01234/{user}"
            self.check(["core"], "rds-db:connect", ["batcher"], database)

    def test_the_emergency_password(self) -> None:
        """Read by the setup job only, and handed to no other account. Other secrets stay as they are."""
        # Written out here and not taken from the linter.
        handing_over = """AcceptCrossAccountReplication AssociateCrossAccountReplica PutResourcePolicy
        ReplicateSecretToRegions""".split()
        secret = f"arn:aws:secretsmanager:eu-central-1:{'1' * 12}:secret:"
        for action in ACTIONS["secretsmanager"]:
            allowed = ["setup"] if action in handing_over or action == "GetSecretValue" else CORE_ROLES
            self.check(["core"], f"secretsmanager:{action}", allowed, secret + "rds!db-01234567-89ab-cdef-0123-456789abcdef-A1")
            self.check(["core"], f"secretsmanager:{action}", CORE_ROLES, secret + "psc/tenants/x-AbC123")

    def test_log_archive(self) -> None:
        self.assertEqual({*ARCHIVE_DELETION, *ARCHIVE_SETTINGS} - set(ACTIONS["s3"]), set())
        for action in ACTIONS["s3"]:
            allowed = [] if action in ARCHIVE_DELETION else ["deployer"] if action in ARCHIVE_SETTINGS else CORE_ROLES
            self.check(["archive"], f"s3:{action}", allowed)
            self.check(["other"], f"s3:{action}", CORE_ROLES)
        for action in ACTIONS["kms"]:
            self.check(["archive"], f"kms:{action}", ["management"] if action in ARCHIVE_KEYS else CORE_ROLES)

    def test_customers_keys(self) -> None:
        tenant = {"aws:ResourceTag/psc:key-class": "tenant"}
        crypto = """Encrypt Decrypt ReEncryptFrom ReEncryptTo GenerateDataKey GenerateDataKeyWithoutPlaintext GenerateDataKeyPair
        GenerateDataKeyPairWithoutPlaintext GenerateMac VerifyMac DeriveSharedSecret""".split()
        offboarding = """ScheduleKeyDeletion CancelKeyDeletion DisableKey PutKeyPolicy DisableKeyRotation ImportKeyMaterial
        DeleteImportedKeyMaterial UpdatePrimaryRegion CreateGrant CreateAlias UpdateAlias DeleteAlias""".split()
        everybody = set(CORE_ROLES) - {"ai"}
        for action in ACTIONS["kms"]:
            allowed: Iterable[str] = everybody
            if action in crypto:
                allowed = ["core", "dlp"]
            elif action in offboarding:
                allowed = ["offboarding"]
            elif action == "ReplicateKey":
                allowed = []  # without the region and the tag
            self.check(["core"], f"kms:{action}", allowed, **tenant)
            # Other keys have their own key policies.
            self.check(["core"], f"kms:{action}", CORE_ROLES, **{"aws:ResourceTag/psc:key-class": "service"})
        for region, tag, allowed in (("eu-west-1", "tenant", everybody), ("us-east-1", "tenant", []), ("eu-west-1", "x", [])):
            keys = {"kms:ReplicaRegion": region, "aws:RequestTag/psc:key-class": tag}
            self.check(["core"], "kms:ReplicateKey", allowed, **tenant, **keys)
        for tags, allowed in ((["psc:key-class", "a"], []), (["a"], everybody)):
            self.check(["core"], "kms:UntagResource", allowed, **tenant, **{"aws:TagKeys": tags})

    def test_every_action_is_decided(self) -> None:
        """A new action of AWS's must be denied or judged harmless; it must not pass unnoticed."""
        decided = {service: {*text.split(), *DEPLOYER_TOO[service].split()} for service, text in MANAGEMENT_ONLY.items()}
        decided |= {
            "account": {"CloseAccount", "DisableRegion", "EnableRegion"},
            "organizations": {"LeaveOrganization"},
            "sts": {"AssumeRole"},
            "guardduty": decided["guardduty"] | NEVER["guardduty"],
            "securityhub": decided["securityhub"] | NEVER["securityhub"] | FINDINGS,
            "iam": {*ROLE_CHANGES, *PROVIDER_CHANGES},
            "s3": {*ARCHIVE_DELETION, *ARCHIVE_SETTINGS},
            "kms": set(ARCHIVE_KEYS),
            "bedrock": {*BEDROCK_KEEPING, *RETENTION_MODE},
            "bedrock-mantle": set(RETENTION_MODE),
            "rds-db": {"connect"},
            "secretsmanager": {a.split(":")[1] for a in scp.SECRET_READING},
        }
        for service in ("backup", "rds"):
            actions = [*BACKUP_DELETION, *BACKUP_SHARING, *BACKUP_SETTINGS]
            decided[service] = {a.split(":")[1] for a in actions if a.startswith(f"{service}:")}
        self.assertEqual(set(AWS["open"]), set(ACTIONS) - {"ecr", "ecr-public"})
        for service, opened in AWS["open"].items():
            with self.subTest(service=service):
                self.assertEqual(sorted([*opened, *decided[service]]), ACTIONS[service])
                for action in opened:
                    for kind, names in KIND.items():
                        self.assertFalse(
                            denied(names, CORE_ROLES["admin"], f"{service}:{action}", CORE_ROLES["admin"]), (kind, action)
                        )

    def test_condition_keys_exist(self) -> None:
        """A key that AWS does not know for an action would make a negated condition deny everybody."""
        seen = 0
        for name in (*scp.POLICIES, "tenant-keys"):
            for statement in json.loads(filled(name))["Statement"]:
                keys = [k for body in statement.get("Condition", {}).values() for k in body if not k.startswith("aws:")]
                for key in keys:
                    for action in scp.kms.as_list(statement["Action"]):
                        self.assertIn(key, AWS["condition_keys"][action])
                        seen += 1
        self.assertEqual(seen, 7)

    def test_the_module_attaches_what_it_lists(self) -> None:
        """Policy IDs are unknown in a plan, so the module's own tests cannot see a mix-up here."""
        code = (scp.DEFAULT_DIR.parents[1] / "modules" / "org-guardrails" / "main.tf").read_text()
        self.assertRegex(
            code, r"for_each += local\.attachments\n +policy_id += aws_organizations_policy\.this\[each\.value\.policy\]\.id\n"
        )

    def test_every_action_exists(self) -> None:
        reads = {"iam:PassRole", "organizations:LeaveOrganization"}
        for name in (*scp.POLICIES, "tenant-keys"):
            for statement in json.loads(filled(name))["Statement"]:
                for action in scp.kms.as_list(statement["Action"]):
                    service, pattern = action.split(":")
                    known = any(fnmatchcase(listed, pattern) for listed in ACTIONS[service])
                    self.assertTrue(known or action in reads, f"{name}: AWS does not list {action}")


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
        for name, count in (("ci-account", 9), ("core-account", 9), ("log-archive", 5), ("platform", 15)):
            with self.subTest(name=name):
                self.check_exact(name, count)

    def check_exact(self, name: str, count: int) -> None:
        path = self.dir / f"{name}.json"
        original = json.loads(path.read_text())
        self.assertEqual(len(original["Statement"]), count)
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
                self.assert_problem(f"{name}: {sid}: not one of the exact statements")
            removed = copy.deepcopy(original)
            del removed["Statement"][i]
            path.write_text(json.dumps(removed))
            self.assert_problem(f"{name}: missing statement {sid}")
        path.write_text(json.dumps(original))
        self.assertEqual(scp.lint(self.dir), [])

    def test_another_excepted_role(self) -> None:
        def add(policy: Any) -> None:
            policy["Statement"][5]["Condition"]["ArnNotEquals"]["aws:PrincipalArn"] = [scp.MANAGEMENT, scp.ecr.DEPLOYER]

        self.edit("ci-account.json", add)
        self.assert_problem("ci-account: GuardedRolesOnlyByManagement: not one of the exact")
        shutil.copyfile(self.dir / "log-archive.json", self.dir / "core-account.json")
        self.assert_problem("core-account: missing statement KeyRolesOnlyByManagement")

    def test_extra_statement_and_size(self) -> None:
        self.edit("ci-account.json", lambda p: p["Statement"].append(scp.deny("Extra", ["s3:*"] * 2000)))
        self.assert_problem("Extra: not one of the exact")
        self.assert_problem("more than AWS's limit")

    def test_stars_only_at_the_end(self) -> None:
        for build, _ in scp.POLICIES.values():
            for statement in build():
                for action in scp.kms.as_list(statement["Action"]):
                    self.assertNotRegex(action, r"[*?].")

    def test_manifest_placeholders_and_files(self) -> None:
        for change, message in (
            ({"policies": {"ci-account": []}}, "policies and their placeholders differ"),
            ({"policies": {}}, "policies and their placeholders differ"),
        ):
            original = (self.dir / "manifest.json").read_text()
            self.edit("manifest.json", lambda m, c=change: m.update(c))
            self.assert_problem(message)
            (self.dir / "manifest.json").write_text(original)
        path = self.dir / "ci-account.json"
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
        good = render.expected()
        self.assertEqual(
            sorted(good),
            ["ci-account", "core-account", "log-archive", "platform", f"tenant-keys-{'1' * 12}", f"tenant-keys-{'2' * 12}"],
        )
        self.assertEqual(render.problems({name: json.dumps(policy) for name, policy in good.items()}), [])
        guard = f"tenant-keys-{'1' * 12}"
        for name, old, new in (
            ("ci-account", "3" * 12, "4" * 12),
            ("ci-account", "3" * 12, "${ci_account_id}"),
            ("platform", "Deny", "Allow"),
            ("platform", SECURITY, "6" * 12),
            (guard, "eu-west-1", "us-west-2"),
            (guard, "1" * 12, "2" * 12),
        ):
            text = {n: json.dumps(policy) for n, policy in good.items()}
            self.assertIn(old, text[name])
            text[name] = text[name].replace(old, new)
            self.assertEqual(len(render.problems(text)), 1, (name, old, new))
        text = {name: json.dumps(policy) for name, policy in good.items()}
        text["platform"], text["log-archive"] = text["log-archive"], text["platform"]
        self.assertEqual(len(render.problems(text)), 2)
        text = {name: json.dumps(policy) for name, policy in good.items()}
        self.assertIn("limit", render.problems(text | {"platform": " " * (scp.MAX_LENGTH + 1)})[0])
        del text["platform"]
        self.assertIn("rendered", render.problems(text)[0])


if __name__ == "__main__":
    unittest.main()
