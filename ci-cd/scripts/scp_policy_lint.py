#!/usr/bin/env python3
"""Linter for the organisation rules, SCPs (ADR-0014 amendment 1; ADR-0015 amendment 4 for the CI account).

Checks the reviewed templates under infrastructure/policies/scp. Each must consist of exactly the statements
that its function here builds: a missing, changed or extra one fails, because an extra condition narrows a Deny.
The CI account's role names come from ecr_policy_lint.py, so its policy and the repository policies agree.

An SCP grants nothing, and does not apply to the management account, to AWS's service-linked roles or to
principals of other accounts. The tenant-key guard is another SCP, checked by kms_policy_lint.py.

It checks the templates; scp_render_check.py checks what the module makes of them. Only a test account shows
what AWS makes of them. Standard library only.
Usage: scp_policy_lint.py [policy-dir]   (default: infrastructure/policies/scp)
"""

from __future__ import annotations

import json
import sys
from collections.abc import Callable
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import ecr_policy_lint as ecr  # noqa: E402
import kms_policy_lint as kms  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "scp"
# AWS's limit, counted without the spaces that the module leaves out.
MAX_LENGTH = 10240

# The role through which the management account acts in this one. It could remove the SCP anyway.
MANAGEMENT = ecr.CI + "OrganizationAccountAccessRole"
GUARDED_ROLES = [*ecr.WRITERS, ecr.DEPLOYER, ecr.CI + "psc-key-admin", MANAGEMENT]

# Everything that is not a push. Patterns, so that most calls that AWS adds are covered too. A pattern has its
# star at the end: AWS has not always taken others in an SCP.
ADMINISTRATION = [
    "ecr:BatchDelete*",
    "ecr:Create*",
    "ecr:Delete*",
    "ecr:Deregister*",
    "ecr:PutImageScanningConfiguration",
    "ecr:PutImageTagMutability",
    "ecr:PutLifecyclePolicy",
    "ecr:PutRegistry*",
    "ecr:PutReplication*",
    "ecr:Register*",
    "ecr:Set*",
    "ecr:Start*",
    "ecr:Stop*",
    "ecr:Tag*",
    "ecr:Untag*",
    "ecr:Update*",
]
# Other ways in or out that we do not use. Removing a registry policy, cache, template or signing setup stays
# possible for the deployer.
UNUSED = [
    "ecr-public:*",
    "ecr:BatchImport*",
    "ecr:CreatePullThroughCacheRule",
    "ecr:CreateRepositoryCreationTemplate",
    "ecr:PutAccountSetting",
    "ecr:PutRegistryPolicy",
    "ecr:PutSigningConfiguration",
    "ecr:Replicate*",
    "ecr:UpdatePullThroughCacheRule",
    "ecr:UpdateRepositoryCreationTemplate",
]
ROLE_CHANGES = [
    "iam:Attach*",
    "iam:Create*",
    "iam:Delete*",
    "iam:Detach*",
    "iam:PassRole",
    "iam:Put*",
    "iam:Tag*",
    "iam:Untag*",
    "iam:Update*",
]
SIGN_IN_PROVIDERS = [
    "iam:AddClientIDToOpenIDConnectProvider",
    "iam:CreateOpenIDConnectProvider",
    "iam:CreateSAMLProvider",
    "iam:DeleteOpenIDConnectProvider",
    "iam:DeleteSAMLProvider",
    "iam:RemoveClientIDFromOpenIDConnectProvider",
    "iam:TagOpenIDConnectProvider",
    "iam:TagSAMLProvider",
    "iam:UntagOpenIDConnectProvider",
    "iam:UntagSAMLProvider",
    "iam:UpdateOpenIDConnectProvider*",
    "iam:UpdateSAMLProvider",
]

# From here on for the other accounts. The account is a star: as a caller that is always the account the SCP
# is attached to. As a resource it is any account, so taking a role needs FROM_INSIDE. A star does not reach
# across a colon, and a role with a path has another name.
ROLE = "arn:aws:iam::*:role/"
# The caller's own account. The template writes $${ for a variable of AWS, because ${ is one of ours. IfExists:
# a request without the key is denied as well.
CALLERS_ACCOUNT = "$${aws:PrincipalAccount}"
FROM_INSIDE = {"StringEqualsIfExists": {"aws:ResourceAccount": CALLERS_ACCOUNT}}
PLATFORM_MANAGEMENT = ROLE + "OrganizationAccountAccessRole"
PLATFORM_DEPLOYER = ROLE + "psc-iac-deployer"
PLATFORM_ROLES = [PLATFORM_DEPLOYER, ROLE + "psc-key-admin", ROLE + "psc-pack-signing-service", PLATFORM_MANAGEMENT]
BACKUP_LIFECYCLE = ROLE + "psc-backup-lifecycle"
# They destroy or create customers' keys, or delete backups.
CORE_MANAGED_ROLES = [ROLE + "psc-tenant-offboarding", ROLE + "psc-tenant-key-provisioner", BACKUP_LIFECYCLE]
# They read customers' data (TENANT_CRYPTO_USERS in kms_policy_lint.py).
CORE_DATA_ROLES = [ROLE + arn.rsplit("/", 1)[1] for arn in kms.TENANT_CRYPTO_USERS]
# They write the audit anchors and the records of a restore, and check both (ADR-0017 amendment 4).
CORE_AUDIT_ROLES = [ROLE + "psc-audit-batcher", ROLE + "psc-audit-restore"]
# The job that sets up the business database with its emergency password (ADR-0024 rev 6).
DATABASE_SETUP = ROLE + "psc-database-setup"
# Reading a secret, and the ways to let another account read it. AWS names the secrets of its databases rds!...
SECRET_READING = [
    "secretsmanager:AcceptCrossAccountReplication",
    "secretsmanager:AssociateCrossAccountReplica",
    "secretsmanager:GetSecretValue",
    "secretsmanager:PutResourcePolicy",
    "secretsmanager:ReplicateSecretToRegions",
]
AUDIT_VERIFIER = ROLE + "psc-audit-verifier"

DETECTION_OFF = [
    "access-analyzer:DeleteAnalyzer",
    "access-analyzer:DeleteServiceLinkedAnalyzer",
    "cloudtrail:DeleteEventDataStore",
    "cloudtrail:DeleteTrail",
    "cloudtrail:StopEventDataStoreIngestion",
    "cloudtrail:StopLogging",
    "config:DeleteConfigRule",
    "config:DeleteConfigurationRecorder",
    "config:DeleteConformancePack",
    "config:DeleteDeliveryChannel",
    "config:DeleteEvaluationResults",
    "config:DeleteOrganization*",
    "config:DeleteServiceLinkedConfigurationRecorder",
    "config:DisassociateResourceTypes",
    "config:StopConfigurationRecorder",
    "ec2:DeleteFlowLogs",
    "guardduty:DeleteDetector",
    "guardduty:DeleteMalwareProtectionPlan",
    "guardduty:DeleteMembers",
    "guardduty:DeletePublishingDestination",
    "guardduty:DisableOrganizationAdminAccount",
    "guardduty:Disassociate*",
    "guardduty:StopMonitoringMembers",
    "route53resolver:DeleteResolverQueryLogConfig",
    "route53resolver:DisassociateResolverQueryLogConfig",
    "securityhub:BatchDisableStandards",
    "securityhub:DeleteMembers",
    "securityhub:Disable*",
    "securityhub:Disassociate*",
]
# Settings that weaken detection or hide findings. Archiving a single finding of GuardDuty is daily work and stays open.
DETECTION_SETTINGS = [
    "access-analyzer:ApplyArchiveRule",
    "access-analyzer:CreateArchiveRule",
    "access-analyzer:DeleteArchiveRule",
    "access-analyzer:UpdateAnalyzer",
    "access-analyzer:UpdateArchiveRule",
    "cloudtrail:DeleteResourcePolicy",
    "cloudtrail:PutEventConfiguration",
    "cloudtrail:PutEventSelectors",
    "cloudtrail:PutInsightSelectors",
    "cloudtrail:PutResourcePolicy",
    "cloudtrail:UpdateEventDataStore",
    "cloudtrail:UpdateTrail",
    "config:DeleteAggregationAuthorization",
    "config:DeleteConfigurationAggregator",
    "config:DeleteRemediationConfiguration",
    "config:DeleteRetentionConfiguration",
    "config:PutConfigRule",
    "config:PutConfigurationAggregator",
    "config:PutConfigurationRecorder",
    "config:PutConformancePack",
    "config:PutDeliveryChannel",
    "config:PutOrganization*",
    "config:PutRemediationConfigurations",
    "config:PutRemediationExceptions",
    "config:PutRetentionConfiguration",
    "guardduty:CreateFilter",
    "guardduty:CreateIPSet",
    "guardduty:CreatePublishingDestination",
    "guardduty:CreateTrustedEntitySet",
    "guardduty:DeleteCustomDetectionRule*",
    "guardduty:DeleteFilter",
    "guardduty:DeleteIPSet",
    "guardduty:DeleteThreat*",
    "guardduty:DeleteTrustedEntitySet",
    "guardduty:UpdateCustomDetectionRule*",
    "guardduty:UpdateDetector",
    "guardduty:UpdateFilter",
    "guardduty:UpdateIPSet",
    "guardduty:UpdateMalware*",
    "guardduty:UpdateMemberDetectors",
    "guardduty:UpdateOrganizationConfiguration",
    "guardduty:UpdatePublishingDestination",
    "guardduty:UpdateThreat*",
    "guardduty:UpdateTrustedEntitySet",
    "route53resolver:PutResolverQueryLogConfigPolicy",
    "securityhub:BatchDeleteAutomationRules",
    "securityhub:BatchUpdateAutomationRules",
    "securityhub:BatchUpdateStandardsControlAssociations",
    "securityhub:CreateAutomationRule*",
    "securityhub:CreateConfigurationPolicy",
    "securityhub:DeleteAggregatorV2",
    "securityhub:DeleteAutomationRuleV2",
    "securityhub:DeleteConfigurationPolicy",
    "securityhub:DeleteFindingAggregator",
    # The second one takes the paid plan when the call names none (ADR-0014 amendment 2).
    "securityhub:EnableSecurityHub",
    "securityhub:EnableSecurityHubV2",
    "securityhub:PutCSPMOrganizationsImportStatus",
    "securityhub:StartConfigurationPolicy*",
    "securityhub:UpdateAggregatorV2",
    "securityhub:UpdateAutomationRuleV2",
    "securityhub:UpdateConfigurationPolicy",
    "securityhub:UpdateFindingAggregator",
    # By a filter, so it can hide everything at once. FINDINGS limits it further.
    "securityhub:UpdateFindings",
    "securityhub:UpdateOrganizationConfiguration",
    "securityhub:UpdateSecurityControl",
    "securityhub:UpdateSecurityHub*",
    "securityhub:UpdateStandardsControl",
]
# Whoever can change a finding can silence the alarm on it. AWS lets an account do so with its own findings. The second
# action stands for the calls BatchUpdateFindings and BatchUpdateFindingsV2. An automation rule changes findings too
# (ADR-0014 amendment 2).
FINDINGS = [
    "securityhub:BatchUpdateAutomationRules",
    "securityhub:BatchUpdateFindings",
    "securityhub:CreateAutomationRule*",
    "securityhub:UpdateAutomationRuleV2",
    "securityhub:UpdateFindings",
]
# An administrator of another organisation could read and change an account's findings. We never use invitations.
INVITATIONS = [
    "guardduty:AcceptAdministratorInvitation",
    "guardduty:AcceptInvitation",
    "securityhub:AcceptAdministratorInvitation",
    "securityhub:AcceptInvitation",
]
ONLY_IN_SECURITY = {"StringNotEquals": {"aws:PrincipalAccount": "${security_account_id}"}}
# How long logs are kept, and what masks, forwards, copies, transforms or encrypts them.
LOG_SETTINGS = [
    "logs:AssociateKmsKey",
    "logs:AssociateSourceToS3TableIntegration",
    "logs:CreateDelivery",
    "logs:CreateExportTask",
    "logs:CreateLogDelivery",
    "logs:CreateScheduledQuery",
    "logs:DeleteAccountPolicy",
    "logs:DeleteDataProtectionPolicy",
    "logs:DeleteDelivery*",
    "logs:DeleteDestination",
    "logs:DeleteLogDelivery",
    "logs:DeleteMetricFilter",
    "logs:DeletePipelineRule",
    "logs:DeleteResourcePolicy",
    "logs:DeleteRetentionPolicy",
    "logs:DeleteSubscriptionFilter",
    "logs:DeleteTransformer",
    "logs:DisassociateKmsKey",
    "logs:DisassociateSourceFromS3TableIntegration",
    "logs:Integrate*",
    "logs:Link",
    "logs:PutAccountPolicy",
    "logs:PutBearerTokenAuthentication",
    "logs:PutDataProtectionPolicy",
    "logs:PutDelivery*",
    "logs:PutDestination*",
    "logs:PutIntegration",
    "logs:PutLogGroupDeletionProtection",
    "logs:PutMetricFilter",
    "logs:PutPipelineRule",
    "logs:PutResourcePolicy",
    "logs:PutRetentionPolicy",
    "logs:PutStorageTierPolicy",
    "logs:PutSubscriptionFilter",
    "logs:PutTransformer",
    "logs:UpdateDeliveryConfiguration",
    "logs:UpdateLogDelivery",
    "logs:UpdateScheduledQuery",
]
# Bedrock's two ways of keeping requests: logging, and storage for "data retention" (ADR-0013 amendment 1).
BEDROCK_KEEPING = [
    "bedrock:PutAccountDataRetentionStorage",
    "bedrock:PutModelInvocationLoggingConfiguration",
    "bedrock:PutOrganizationDataRetentionStorage",
    "bedrock:PutProjectDataRetentionStorage",
]
RETENTION_MODE = ["PutAccountDataRetention", "CreateProject", "UpdateProject"]
# An AI analysis of findings may leave the region, and for a malware scan AWS copies disks into an account of its own
# or reads stored files (ADR-0013 amendment 3). The one feature of Security Hub that is switched on by hand scans our
# networks, without the authorisation that our own tests need (ADR-0014 amendment 2).
ANALYSIS_AND_SCANS = [
    "guardduty:CreateInvestigation",
    "guardduty:CreateMalwareProtectionPlan",
    "guardduty:SendObjectMalwareScan",
    "guardduty:StartMalwareScan",
    "securityhub:EnableSecurityHubFeatureV2",
]
BACKUP_DELETION = [
    "backup:DeleteBackupVault",
    "backup:DeleteBackupVaultLockConfiguration",
    "backup:DeleteRecoveryPoint",
    "backup:Disassociate*",
    "backup:UpdateRecoveryPointLifecycle",
    "rds:DeleteDBClusterAutomatedBackup",
    "rds:DeleteDBClusterGroupAutomatedBackup",
    "rds:DeleteDBClusterGroupSnapshot",
    "rds:DeleteDBClusterSnapshot",
    "rds:DeleteDBInstanceAutomatedBackup",
    "rds:DeleteDBSnapshot",
    "rds:StopDBInstanceAutomatedBackupsReplication",
]
# An export to a bucket is a copy as well.
BACKUP_SHARING = [
    "backup:AssociateBackupVaultMpaApprovalTeam",
    "backup:CreateBackupAccessPoint",
    "backup:PutBackupVaultSharingPolicy",
    "rds:CreateIntegration",
    "rds:ModifyDBClusterSnapshotAttribute",
    "rds:ModifyDBSnapshotAttribute",
    "rds:StartExportTask",
]
# What ends or shortens backups without deleting one: a vault's access and lock, the plans, and the databases.
# Setting a database's backup retention to 0 deletes its automated backups, and no condition key shows that.
BACKUP_SETTINGS = [
    "backup:DeleteBackupPlan",
    "backup:DeleteBackupSelection",
    "backup:DeleteBackupVaultAccessPolicy",
    "backup:PutBackupVaultAccessPolicy",
    "backup:PutBackupVaultLockConfiguration",
    "backup:StopBackupJob",
    "backup:UpdateBackupPlan",
    "backup:UpdateRegionSettings",
]
# The parameter groups hold the database's audit settings. ADR-0017 forbids blue/green deployments.
DATABASE_CHANGES = [
    "rds:CreateBlueGreenDeployment",
    "rds:DeleteDBCluster",
    "rds:DeleteDBClusterGroup",
    "rds:DeleteDBInstance",
    "rds:DeleteGlobalCluster",
    "rds:ModifyDBCluster",
    "rds:ModifyDBClusterGroup",
    "rds:ModifyDBClusterParameterGroup",
    "rds:ModifyDBInstance",
    "rds:ModifyDBParameterGroup",
    "rds:ModifyGlobalCluster",
    "rds:RemoveFromGlobalCluster",
    "rds:ResetDBClusterParameterGroup",
    "rds:ResetDBParameterGroup",
    "rds:SwitchoverBlueGreenDeployment",
]
ARCHIVE_DELETION = [
    "s3:BypassGovernanceRetention",
    "s3:DeleteBucket",
    "s3:DeleteObject*",
    "s3:ReplicateDelete",
    # To a key of a foreign account, for example.
    "s3:UpdateObjectEncryption",
]
ARCHIVE_SETTINGS = [
    "s3:DeleteBucketPolicy",
    "s3:PauseReplication",
    "s3:PutAccountPublicAccessBlock",
    "s3:PutBucketAbac",
    "s3:PutBucketAcl",
    "s3:PutBucketLogging",
    "s3:PutBucketObjectLockConfiguration",
    "s3:PutBucketOwnershipControls",
    "s3:PutBucketPolicy",
    "s3:PutBucketPublicAccessBlock",
    "s3:PutBucketVersioning",
    "s3:PutEncryptionConfiguration",
    "s3:PutLifecycleConfiguration",
    "s3:PutObjectLegalHold",
    "s3:PutObjectRetention",
    "s3:PutReplicationConfiguration",
    # Reports and events of S3's own carry the names of objects past the bucket policy; requester-pays keeps
    # writers of other accounts out; a default storage class could make new objects unreadable.
    "s3:CreateBucketMetadataTableConfiguration",
    "s3:PutAnalyticsConfiguration",
    "s3:PutBucketCORS",
    "s3:PutBucketDefaultStorageClass",
    "s3:PutBucketNotification",
    "s3:PutBucketRequestPayment",
    "s3:PutBucketWebsite",
    "s3:PutIntelligentTieringConfiguration",
    "s3:PutInventoryConfiguration",
    "s3:PutMetricsConfiguration",
    "s3:PutStorageLensConfiguration",
    "s3:UpdateBucketMetadataAnnotationTableConfiguration",
    "s3:UpdateBucketMetadataInventoryTableConfiguration",
    "s3:UpdateBucketMetadataJournalTableConfiguration",
]
# Without its key an archive is as good as deleted.
ARCHIVE_KEYS = ["kms:DeleteImportedKeyMaterial", "kms:DisableKey", "kms:PutKeyPolicy", "kms:ScheduleKeyDeletion"]


def deny(sid: str, action: Any, condition: Any = None, resource: Any = "*") -> dict[str, Any]:
    body = {"Sid": sid, "Effect": "Deny", "Action": action, "Resource": resource}
    return body if condition is None else body | {"Condition": condition}


def but(*roles: str) -> dict[str, Any]:
    """Everybody except these roles, in any account. A negated condition also matches when its key is missing."""
    return {"ArnNotLike": {"aws:PrincipalArn": list(roles)}}


def platform() -> list[dict[str, Any]]:
    """For every platform account, through the organisational unit that holds them."""

    def only_none(service: str) -> dict[str, Any]:
        return {"StringNotEquals": {f"{service}:DataRetentionMode": "none"}}

    return [
        deny("LogsDeletedOnlyByManagement", ["logs:DeleteLogGroup", "logs:DeleteLogStream"], but(PLATFORM_MANAGEMENT)),
        deny("LogSettingsByOthers", LOG_SETTINGS, but(PLATFORM_DEPLOYER, PLATFORM_MANAGEMENT)),
        deny("DetectionOffOnlyByManagement", DETECTION_OFF, but(PLATFORM_MANAGEMENT)),
        deny("DetectionSettingsByOthers", DETECTION_SETTINGS, but(PLATFORM_DEPLOYER, PLATFORM_MANAGEMENT)),
        deny("BedrockKeepsNoRequests", BEDROCK_KEEPING),
        deny("FindingsChangedOnlyInSecurity", FINDINGS, ONLY_IN_SECURITY),
        deny("NoForeignAdministrator", INVITATIONS),
        deny("NoAiAnalysisOrScan", ANALYSIS_AND_SCANS),
        # Two endpoints with separate settings. A call that names no mode is denied as well.
        deny("BedrockRetentionOnlyNone", [f"bedrock:{a}" for a in RETENTION_MODE], only_none("bedrock")),
        deny("MantleRetentionOnlyNone", [f"bedrock-mantle:{a}" for a in RETENTION_MODE], only_none("bedrock-mantle")),
        deny("GuardedRolesOnlyByManagement", ROLE_CHANGES, but(PLATFORM_MANAGEMENT), PLATFORM_ROLES),
        deny("GuardedRolesNotTakenFromInside", "sts:AssumeRole", FROM_INSIDE, PLATFORM_ROLES),
        deny("SignInProvidersOnlyByManagement", SIGN_IN_PROVIDERS, but(PLATFORM_MANAGEMENT)),
        # A region that is switched off takes its keys, backups and detection with it; a new one has no detection.
        deny("RegionsOnlyByManagement", ["account:DisableRegion", "account:EnableRegion"], but(PLATFORM_MANAGEMENT)),
        deny("StayInTheOrganisation", ["account:CloseAccount", "organizations:LeaveOrganization"]),
    ]


def core_account() -> list[dict[str, Any]]:
    """For each core account, besides platform() and the tenant-key guard, whose exceptions it protects."""
    return [
        deny("KeyRolesOnlyByManagement", ROLE_CHANGES, but(PLATFORM_MANAGEMENT), CORE_MANAGED_ROLES),
        deny(
            "DataAndAuditRolesByOthers",
            ROLE_CHANGES,
            but(PLATFORM_DEPLOYER, PLATFORM_MANAGEMENT),
            [*CORE_DATA_ROLES, *CORE_AUDIT_ROLES, DATABASE_SETUP],
        ),
        deny(
            "CoreRolesNotTakenFromInside",
            "sts:AssumeRole",
            FROM_INSIDE,
            [*CORE_MANAGED_ROLES, *CORE_DATA_ROLES, *CORE_AUDIT_ROLES, DATABASE_SETUP],
        ),
        deny("BackupsDeletedOnlyByLifecycle", BACKUP_DELETION, but(BACKUP_LIFECYCLE)),
        deny("BackupsNotShared", BACKUP_SHARING),
        deny("BackupSettingsByOthers", BACKUP_SETTINGS, but(PLATFORM_DEPLOYER, PLATFORM_MANAGEMENT)),
        deny("DatabaseChangesByOthers", DATABASE_CHANGES, but(PLATFORM_DEPLOYER, PLATFORM_MANAGEMENT)),
        # AWS asks no password for this, so whoever may do it could be any database user it is set up for.
        deny("DatabaseLoginOnlyByBatcher", "rds-db:connect", but(ROLE + "psc-audit-batcher")),
        # Reading many at once needs the same right for each, so it is refused as well.
        deny("MasterPasswordOnlyBySetup", SECRET_READING, but(DATABASE_SETUP), "arn:aws:secretsmanager:*:*:secret:rds!*"),
    ]


def log_archive() -> list[dict[str, Any]]:
    """For the log-archive account, besides platform(). Expiry rules are not principals and keep working."""
    return [
        deny("ArchiveNotDeleted", ARCHIVE_DELETION),
        deny("ArchiveSettingsByOthers", ARCHIVE_SETTINGS, but(PLATFORM_DEPLOYER)),
        deny("ArchiveKeysOnlyByManagement", ARCHIVE_KEYS, but(PLATFORM_MANAGEMENT)),
        deny("VerifierByOthers", ROLE_CHANGES, but(PLATFORM_DEPLOYER, PLATFORM_MANAGEMENT), AUDIT_VERIFIER),
        deny("VerifierNotTakenFromInside", "sts:AssumeRole", FROM_INSIDE, AUDIT_VERIFIER),
    ]


def ci_account() -> list[dict[str, Any]]:
    """For the CI account, besides platform(). A negated condition also matches when its key is missing."""
    ecr_roles = {"ArnNotEquals": {"aws:PrincipalArn": [*ecr.WRITERS, ecr.DEPLOYER]}}
    writers = {"ArnNotEquals": {"aws:PrincipalArn": ecr.WRITERS}}
    deployer = {"ArnNotEquals": {"aws:PrincipalArn": ecr.DEPLOYER}}
    management = {"ArnNotEquals": {"aws:PrincipalArn": MANAGEMENT}}
    regions = {"StringNotEquals": {"aws:RequestedRegion": ["${registry_regions}"]}}
    return [
        # Any other Put, also a future one. The next two statements divide the known ones among the three roles.
        deny("RegistryPutsByOthers", "ecr:Put*", ecr_roles),
        deny("RegistryPushingByOthers", ecr.PUSH, writers),
        deny("RegistryAdministrationByOthers", ADMINISTRATION, deployer),
        deny("RegistryFeaturesNotUsed", UNUSED),
        deny("RegistryOnlyInItsRegions", "ecr:*", regions),
        deny("GuardedRolesOnlyByManagement", ROLE_CHANGES, management, GUARDED_ROLES),
        # For callers inside the account. A service, another account or a sign-in provider is not one of them.
        deny("GuardedRolesNotTakenFromInside", "sts:AssumeRole", None, GUARDED_ROLES),
        deny("SignInProvidersOnlyByManagement", SIGN_IN_PROVIDERS, management),
        deny("StayInTheOrganisation", "organizations:LeaveOrganization"),
    ]


# Name: the statements, and the placeholders the template may use. The file is <name>.json.
POLICIES: dict[str, tuple[Callable[[], list[dict[str, Any]]], set[str]]] = {
    "ci-account": (ci_account, {"ci_account_id", "registry_regions"}),
    "core-account": (core_account, set()),
    "log-archive": (log_archive, set()),
    "platform": (platform, {"security_account_id"}),
}


def check_policy(name: str, policy: dict[str, Any]) -> list[str]:
    errors = [] if policy.get("Version") == "2012-10-17" else ["Version must be 2012-10-17"]
    if extra := sorted(set(policy) - {"Version", "Statement"}):
        errors.append(f"unexpected policy members {extra}")
    wanted = {s["Sid"]: s for s in POLICIES[name][0]()}
    seen: set[str] = set()
    for actual in kms.as_list(policy.get("Statement")):
        sid = actual.get("Sid")
        if not sid or sid in seen:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        seen.add(sid)
        if actual != wanted.get(sid):
            errors.append(f"{sid}: not one of the exact statements this policy must have")
    errors += [f"missing statement {sid}" for sid in wanted if sid not in seen]
    if (length := len(json.dumps(policy, separators=(",", ":")))) > MAX_LENGTH:
        errors.append(f"{length} characters, more than AWS's limit of {MAX_LENGTH}")
    return errors


def lint(policy_dir: Path) -> list[str]:
    files = {p.name for p in policy_dir.glob("*.json")}
    wanted = {"manifest.json", *(f"{name}.json" for name in POLICIES)}
    if files != wanted:
        return [f"the files must be {sorted(wanted)}, found {sorted(files)}"]
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
    except kms.LintError as error:
        return [f"manifest: {error}"]
    problems = []
    if manifest["policies"] != {name: sorted(variables) for name, (_, variables) in POLICIES.items()}:
        problems.append("manifest: policies and their placeholders differ from scp_policy_lint.py")
    for name, (_, variables) in POLICIES.items():
        text = (policy_dir / f"{name}.json").read_text(encoding="utf-8")
        errors = [
            f"undeclared placeholder ${{{p}}}"
            for p in sorted(set(kms.PLACEHOLDER.findall(text.replace(CALLERS_ACCOUNT, ""))) - variables)
        ]
        try:
            errors += check_policy(name, kms.load(text))
        except kms.LintError as error:
            errors.append(str(error))
        problems += [f"{name}: {error}" for error in errors]
    return problems


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"scp-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"scp-policy: {len(POLICIES)} organisation rules pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
