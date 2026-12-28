"""Tests for the alarms on CloudTrail, their linter and render check (standard library only; run with python3 -I)."""

from __future__ import annotations

import copy
import json
import re
import shutil
import sys
import tempfile
import unittest
from collections.abc import Callable
from pathlib import Path
from typing import Any

sys.path[:0] = [str(Path(__file__).resolve().parents[1]), str(Path(__file__).resolve().parent)]

import detection_policy_lint as lint  # noqa: E402
import detection_render_check as render  # noqa: E402
import ecr_policy_lint as ecr  # noqa: E402
import kms_policy_lint as kms  # noqa: E402
import scp_policy_lint as scp  # noqa: E402
from filter_evaluator import matches  # noqa: E402

CORE, ARCHIVE, MANAGEMENT, SECURITY = "1" * 12, render.ARCHIVE, render.MANAGEMENT, render.SECURITY
ALARMS: dict[str, Any] = json.loads(render.filled("alarms"))["alarms"]
PATTERNS = lint.filters(ALARMS)
ANCHORS = "psc-cell-1-prod-audit-anchors-eu-north-1-a1b2c3d4"
SCP_DENIAL = (
    "User: arn:aws:sts::111111111111:assumed-role/Admin/x is not authorized to perform: kms:DisableKey on resource: y "
    "with an explicit deny in a service control policy: arn:aws:organizations::555555555555:policy/o-a1b2c3d4e5/z"
)


def event(call: str, role: str | None = "Admin", account: str = CORE, **changes: Any) -> dict[str, Any]:
    """A CloudTrail event in the form that AWS documents. call is service:Name; a member None is left out."""
    service, name = call.split(":")
    identity: dict[str, Any] = {"type": "AssumedRole", "accountId": account}
    if role:
        identity["sessionContext"] = {"sessionIssuer": {"type": "Role", "userName": role}}
    result = {
        "eventVersion": "1.11",
        "userIdentity": identity,
        "eventSource": f"{service}.amazonaws.com",
        "eventName": name,
        "awsRegion": "eu-central-1",
        "requestParameters": {},
        "readOnly": False,
        "eventType": "AwsApiCall",
        "managementEvent": True,
        "recipientAccountId": account,
        "eventCategory": "Management",
    } | changes
    return {key: value for key, value in result.items() if value is not None}


def data(call: str, role: str | None = "Admin", account: str = CORE, **changes: Any) -> dict[str, Any]:
    return event(call, role, account, managementEvent=False, eventCategory="Data", **changes)


def fired(what: dict[str, Any]) -> set[str]:
    return {name.rsplit("-", 1)[0] for name, pattern in PATTERNS.items() if matches(pattern, what)}


# Without the name of the role or file these cannot be told from everyday calls (README.md).
DETAILS_NEEDED = {("C-07", "AssumeRole"), ("D-09", "PutObject")}
SAMPLES = {
    lint_value: sample
    for lint_value, sample in (
        ("%service\\scontrol\\spolicy%", "an explicit deny in a service control policy"),
        ("%^[Pp][Ss][Cc]-%", "psc-core"),
        ("%^[Oo][Rr][Gg][Aa][Nn][Ii][Zz][Aa][Tt][Ii][Oo][Nn][Aa][Cc][Cc][Oo][Uu][Nn][Tt]%", "OrganizationAccountAccessRole"),
    )
}


MASTER_SECRET = {"requestParameters": {"secretId": "rds!db-01234567-89ab-cdef-0123-456789abcdef"}}


def role(name: str) -> dict[str, Any]:
    return {"requestParameters": {"roleName": name}}


class AlarmsTest(unittest.TestCase):
    def test_what_must_raise_an_alarm(self) -> None:
        for alarm, what in (
            ("C-01", event("cloudtrail:StopLogging")),
            ("C-01", event("cloudtrail:PutEventSelectors", "psc-iac-deployer")),
            ("C-01b", event("config:PutConfigRule")),
            ("C-01", event("config:StopConfigurationRecorder")),
            ("C-01", event("guardduty:UpdateDetector")),
            ("C-01", event("securityhub:DisableSecurityHub")),
            ("C-01b", event("access-analyzer:DeleteAnalyzer")),
            ("C-01", event("ec2:DeleteFlowLogs")),
            ("C-01", event("route53resolver:DisassociateResolverQueryLogConfig")),
            ("C-01b", event("monitoring:DisableAlarmActions", account=MANAGEMENT)),
            ("C-01b", event("sns:Unsubscribe", account=MANAGEMENT)),
            ("C-01b", event("sns:PutDataProtectionPolicy", account=MANAGEMENT)),
            ("C-02", event("organizations:DetachPolicy", account=MANAGEMENT)),
            ("C-02", event("account:EnableRegion", account=MANAGEMENT)),
            ("C-03", event("logs:DeleteLogGroup")),
            ("C-03", event("logs:DeleteMetricFilter", account=MANAGEMENT)),
            ("C-03", event("logs:PutRetentionPolicy", "psc-iac-deployer")),
            ("C-01b", event("sns:Unsubscribe", account=SECURITY)),
            ("C-01b", event("events:RemoveTargets", account=SECURITY)),
            ("C-01b", event("events:DisableRule", account=SECURITY)),
            ("C-01b", event("guardduty:UpdateOrganizationConfiguration", account=SECURITY)),
            ("C-01b", event("guardduty:CreateInvestigation", account=SECURITY)),
            ("C-01b", event("guardduty:StartMalwareScan")),
            ("C-01b", event("guardduty:CreatePublishingDestination")),
            ("C-01b", event("guardduty:AcceptAdministratorInvitation", account=MANAGEMENT)),
            ("C-01b", event("securityhub:AcceptInvitation", account=MANAGEMENT)),
            ("C-01b", event("securityhub:AcceptAdministratorInvitation")),
            ("C-06", event("iam:DeleteRolePolicy", account=SECURITY, **role("psc-findings-forwarder"))),
            ("C-03", event("oam:CreateLink")),
            ("C-04", event("s3:PutBucketObjectLockConfiguration", account=ARCHIVE)),
            ("C-04", event("s3:PutBucketLifecycle", "psc-iac-deployer", ARCHIVE)),
            ("C-04", data("s3:PutObjectRetention", account=ARCHIVE)),
            ("C-04", data("s3:DeleteObject", account=ARCHIVE)),
            ("C-04", data("s3:PutObject", "psc-audit-batcher", errorCode="AccessDenied")),
            ("C-04", event("kms:PutKeyPolicy", account=ARCHIVE)),
            ("C-05", event("s3:PutBucketReplication")),
            ("C-05", event("s3:DeleteBucketEncryption", "psc-iac-deployer")),
            ("C-05", event("s3:PutAccountPublicAccessBlock")),
            ("C-06", event("iam:UpdateAssumeRolePolicy", **role("psc-core"))),
            ("C-06", event("iam:CreateRole", account=ARCHIVE, **role("OrganizationAccountAccessRole"))),
            ("C-06", event("iam:PutRolePolicy", **role("PSC-core"))),
            ("C-06", event("iam:PutRolePolicy", **role("organizationaccountaccessrole"))),
            ("C-06", event("iam:CreatePolicyVersion")),
            ("C-06", event("iam:CreateOpenIDConnectProvider")),
            ("C-06", event("iam:CreateWorkloadIdentityProvider")),
            ("C-07", event("s3:ListBuckets", None, readOnly=True, userIdentity={"type": "Root", "accountId": CORE})),
            ("C-07", event("signin:ConsoleLogin", None, userIdentity={"type": "Root"}, eventType="AwsConsoleSignIn")),
            ("C-07", event("sts:AssumeRoot")),
            (
                "C-07",
                event(
                    "sts:AssumeRole",
                    readOnly=True,
                    requestParameters={"roleArn": f"arn:aws:iam::{CORE}:role/OrganizationAccountAccessRole"},
                ),
            ),
            ("C-11", event("kms:DisableKey")),
            ("C-11", event("kms:PutKeyPolicy", "psc-tenant-key-provisioner")),
            ("C-11", event("kms:CreateKey")),
            ("C-11", event("kms:CreateKey", None)),
            ("C-11", event("kms:ReplicateKey")),
            ("C-11", event("kms:CreateGrant")),
            ("C-12", data("s3:DeleteObject")),
            ("C-12", data("s3:DeleteObjects", None)),
            ("C-13", event("sqs:PurgeQueue")),
            ("C-14", event("ec2:CreateRoute")),
            ("C-14", event("route53resolver:UpdateFirewallConfig")),
            ("C-14", event("ecs:RegisterTaskDefinition", "psc-iac-deployer")),
            ("C-14", event("ecs:RunTask")),
            ("C-14", event("ecs:ExecuteCommand")),
            ("C-14", event("events:PutRule")),
            (
                "C-14",
                event("events:PutTargets", userIdentity={"type": "AssumedRole", "invokedBy": "cloudformation.amazonaws.com"}),
            ),
            ("C-15", event("ecr:SetRepositoryPolicy")),
            ("C-15", event("ecr:BatchDeleteImage", "psc-iac-deployer")),
            ("C-15", event("ecr:PutImage")),
            ("C-15", event("ecr-public:CreateRepository")),
            ("C-16", event("secretsmanager:GetSecretValue", "psc-database-setup", readOnly=True, **MASTER_SECRET)),
            (
                "C-16",
                event(
                    "secretsmanager:GetSecretValue",
                    readOnly=True,
                    requestParameters={"secretId": f"arn:aws:secretsmanager:eu-central-1:{CORE}:secret:rds!db-0123-AbC123"},
                ),
            ),
            ("C-16", event("secretsmanager:ReplicateSecretToRegions")),
            ("C-16", event("secretsmanager:PutResourcePolicy")),
            ("S-03b", event("kms:DisableKey", errorCode="AccessDenied", errorMessage=SCP_DENIAL)),
            ("S-03", event("ecr:DescribeImages", readOnly=True, errorCode="AccessDenied", errorMessage=SCP_DENIAL)),
            ("S-07", event("bedrock:PutModelInvocationLoggingConfiguration")),
            ("S-07", event("bedrock-mantle:PutAccountDataRetention")),
            ("D-09", event("rds:RestoreDBClusterToPointInTime")),
            ("D-09", event("rds:FailoverGlobalCluster")),
            ("D-09", event("rds:RebootDBInstance")),
            ("D-09", data("s3:PutObject", "psc-audit-restore", requestParameters={"key": "restores/1/body.json"})),
            ("D-10", event("rds:DeleteDBSnapshot")),
            ("D-10", event("backup:DeleteRecoveryPoint", None)),
            ("D-10", event("rds:ModifyDBInstance", "psc-iac-deployer")),
            ("D-10", event("rds:ModifyDBSnapshotAttribute", "psc-backup-lifecycle")),
        ):
            with self.subTest(alarm=alarm, call=what["eventName"]):
                self.assertIn(alarm, fired(what))
                refused = what | {"errorCode": what.get("errorCode", "AccessDenied")}
                self.assertIn(alarm, fired(refused), "refused as well")
                # AWS often leaves out the details of a refused call, and these two flags are optional.
                bare = {k: v for k, v in refused.items() if k not in ("requestParameters", "readOnly", "eventCategory")}
                if (alarm, what["eventName"]) not in DETAILS_NEEDED:
                    self.assertIn(alarm, fired(bare), "without details")

    def test_the_way_of_the_findings_is_watched(self) -> None:
        """The linter alone would not notice a missing name here (OWN_ADDITIONS)."""
        for call in """DeleteRule DisableRule PutPermission PutRule PutTargets RemovePermission RemoveTargets
        UpdateEventBus""".split():
            self.assertIn("C-01b", fired(event(f"events:{call}", account=SECURITY)), call)
            self.assertNotIn("C-01b", fired(event(f"events:{call}")), call)

    def test_a_user_with_the_name_of_an_excepted_role(self) -> None:
        """GetFederationToken gives a user a session whose issuer is that user."""
        for alarm, call, name in (
            ("C-11", "kms:CreateKey", "psc-tenant-key-provisioner"),
            ("C-12", "s3:DeleteObject", "psc-dlp-stage"),
            ("C-14", "ecs:RunTask", "psc-parser-launcher"),
            ("C-15", "ecr:PutImage", "psc-ci-image-pusher"),
            ("D-10", "rds:DeleteDBSnapshot", "psc-backup-lifecycle"),
        ):
            self.assertNotIn(alarm, fired(event(call, name)))
            issuer = {"type": "IAMUser", "userName": name}
            identity = {"type": "FederatedUser", "sessionContext": {"sessionIssuer": issuer}}
            self.assertIn(alarm, fired(event(call, userIdentity=identity)), alarm)
            self.assertIn(alarm, fired(event(call, userIdentity={"type": "IAMUser", "userName": name})), alarm)

    def test_what_must_stay_quiet(self) -> None:
        for what in (
            event("kms:CreateKey", "psc-tenant-key-provisioner"),
            event("kms:ReplicateKey", "psc-tenant-key-provisioner"),
            event("kms:CreateGrant", userIdentity={"type": "AssumedRole", "invokedBy": "rds.amazonaws.com"}),
            event("kms:Decrypt", "psc-core", readOnly=True),
            event("iam:CreateRole", errorCode="EntityAlreadyExists", **role("somebody-else")),
            event("kms:DescribeKey", readOnly=True),
            event("secretsmanager:GetSecretValue", "psc-core", readOnly=True, requestParameters={"secretId": "psc/tenants/x"}),
            data("s3:DeleteObject", "psc-dlp-stage"),
            data("s3:PutObject", "psc-audit-batcher", requestParameters={"key": "chains/platform/000000000001.json"}),
            data("s3:PutObject", "psc-audit-batcher", ARCHIVE, requestParameters={"key": "chains/platform/1.json"}),
            data("s3:PutObject", "psc-audit-batcher", errorCode="PreconditionFailed"),
            event("s3:GetBucketPolicy", readOnly=True),
            event("s3:GetBucketPolicy", account=ARCHIVE, readOnly=True),
            event("iam:CreateRole", **role("somebody-else")),
            event("iam:GetRole", readOnly=True, **role("psc-core")),
            event("sts:AssumeRole", readOnly=True, requestParameters={"roleArn": f"arn:aws:iam::{CORE}:role/psc-core"}),
            event("ecs:RunTask", "psc-parser-launcher"),
            event("events:PutRule", userIdentity={"type": "AssumedRole", "invokedBy": "guardduty.amazonaws.com"}),
            event("ecr:PutImage", "psc-ci-image-pusher", errorCode=None),
            event("ecr:PutImage", "psc-ci-image-signer"),
            event("ecr:InitiateLayerUpload", "psc-ci-image-pusher"),
            event("ecr:BatchGetImage", readOnly=True),
            event("rds:DeleteDBSnapshot", "psc-backup-lifecycle"),
            event("rds:DescribeDBInstances", readOnly=True),
            event("logs:CreateLogStream"),
            event("monitoring:PutMetricAlarm"),
            event("organizations:ListAccounts", readOnly=True),
            event("s3:ListBuckets", None, readOnly=True, userIdentity={"type": "Root", "invokedBy": "support.amazonaws.com"}),
            event(
                "dynamodb:DescribeTable", readOnly=True, errorCode="AccessDenied", errorMessage="no identity-based policy allows"
            ),
        ):
            with self.subTest(call=what["eventName"], who=what["userIdentity"]):
                self.assertEqual(fired(what), set())

    def test_every_call_that_an_organisation_rule_guards(self) -> None:
        """Through the filters' text and not the linter's own logic, in an account where the rule applies."""
        uncovered = json.loads((lint.DEFAULT_DIR / "manifest.json").read_text())["notCovered"]
        guarded = lint.guarded_calls()
        self.assertGreater(len(guarded), 250)
        for action, archive_only in sorted(guarded.items()):
            if action in uncovered or action == "sts:AssumeRole":  # C-07, for the management role
                continue
            named = role("psc-core") if action.startswith("iam:") and "Role" in action else {}
            named = MASTER_SECRET if action == "secretsmanager:GetSecretValue" else named
            for account in (ARCHIVE,) if archive_only else (CORE, "3" * 12, ARCHIVE):
                self.assertTrue(fired(event(action, account=account, **named)), (action, account))

    def test_every_filter_can_fire(self) -> None:
        """An event built from each rule alone, so that no filter contradicts itself."""
        for alarm, body in ALARMS.items():
            for number, rule in enumerate(body["rules"], 1):
                name = rule.get("names", ["Anything"])[0].replace("*", "")
                source = rule.get("source", "bedrock.amazonaws.com").removesuffix(".amazonaws.com")
                what = event(f"{source}:{name}")
                for field, values in rule.get("is", {}).items():
                    *path, last = field.split(".")
                    at = what
                    for part in path:
                        at = at.setdefault(part, {})
                    at[last] = SAMPLES.get(values[0], values[0].strip("*"))
                self.assertTrue(matches(PATTERNS[f"{alarm}-{number:02d}"], what), (alarm, number))

    def test_guarded_roles_are_all_watched(self) -> None:
        names = {arn.rsplit("/", 1)[1] for arn in [*scp.GUARDED_ROLES, *scp.PLATFORM_ROLES, *scp.CORE_MANAGED_ROLES]}
        names |= {
            arn.rsplit("/", 1)[1] for arn in [*scp.CORE_DATA_ROLES, *scp.CORE_AUDIT_ROLES, scp.AUDIT_VERIFIER, scp.DATABASE_SETUP]
        }
        self.assertGreater(len(names), 12)
        for name in names | {"psc-trail-delivery"}:
            self.assertIn("C-06", fired(event("iam:PutRolePolicy", **role(name))), name)

    def test_exceptions_name_roles_that_are_protected(self) -> None:
        """An alarm must not leave out a role that anybody could create or change."""
        excepted = {n for b in ALARMS.values() for r in b["rules"] for n in r.get("others_than", [])}
        protected = {a.rsplit("/", 1)[1] for a in [*scp.CORE_MANAGED_ROLES, *scp.CORE_DATA_ROLES, *ecr.WRITERS]}
        # The launcher starts parser tasks, and its role changes only through the deployer (C-06 reports it).
        self.assertEqual(excepted - protected, {"psc-parser-launcher"})


def finding(severity: float, **changes: Any) -> dict[str, Any]:
    """A finding as EventBridge delivers it, in the form that AWS documents, with what must not be passed on."""
    return {
        "version": "0",
        "source": "aws.guardduty",
        "detail-type": "GuardDuty Finding",
        "account": SECURITY,
        "region": "us-west-2",
        "detail": {
            "accountId": CORE,
            "region": "us-west-2",
            "id": "finding-number-1",
            "type": "UnauthorizedAccess:IAMUser/InstanceCredentialExfiltration.OutsideAWS",
            "severity": severity,
            "updatedAt": "2026-12-27T08:00:00.000Z",
            "title": "Credentials of alice were used from 203.0.113.7",
            "resource": {"accessKeyDetails": {"userName": "alice"}},
        },
    } | changes


def rule_matches(pattern: dict[str, Any], what: dict[str, Any]) -> bool:
    """The part of EventBridge's matching that our rule uses."""
    for key, wanted in pattern.items():
        value = what.get(key)
        if isinstance(value, list) and len(value) == 1:  # EventBridge looks into lists; ours holds one finding
            (value,) = value
        if isinstance(wanted, dict):
            if not isinstance(value, dict) or not rule_matches(wanted, value):
                return False
        elif not any(value == w or (isinstance(w, dict) and fits(w, value)) for w in wanted):
            return False
    return True


def fits(condition: dict[str, Any], value: Any) -> bool:
    if set(condition) == {"wildcard"}:
        return (
            isinstance(value, str)
            and re.fullmatch(".*".join(map(re.escape, condition["wildcard"].split("*"))), value) is not None
        )
    ((kind, (sign, limit)),) = condition.items()
    if (kind, sign) != ("numeric", ">="):
        raise ValueError(condition)
    return isinstance(value, int | float) and value >= limit


class GuardDutyTest(unittest.TestCase):
    config = json.loads((lint.DEFAULT_DIR / "guardduty.json").read_text())

    def test_which_findings_raise_the_alarm(self) -> None:
        pattern = render.finding_pattern(self.config["minimumSeverity"])
        for severity, wanted in ((1.0, False), (6.9, False), (7, True), (7.0, True), (8.9, True), (9.5, True), (10, True)):
            self.assertEqual(rule_matches(pattern, finding(severity)), wanted, severity)
        self.assertFalse(rule_matches(pattern, finding(9, source="our.own")))
        self.assertFalse(rule_matches(pattern, finding(9, **{"detail-type": "GuardDuty Malware Protection Object Scan Result"})))

    def test_the_message_holds_nothing_personal(self) -> None:
        what, text = finding(8), self.config["message"]["text"]
        for name, path in self.config["message"]["paths"].items():
            value: Any = what
            for part in path.removeprefix("$.").split("."):
                value = value[part]
            text = text.replace(f"<{name}>", str(value))
        self.assertNotIn("<", text)
        for shown in (CORE, "us-west-2", "InstanceCredentialExfiltration", "finding-number-1", "severity 8"):
            self.assertIn(shown, text)
        for hidden in ("alice", "203.0.113.7", "Credentials of"):
            self.assertNotIn(hidden, text)

    def test_the_provider_knows_the_home_regions(self) -> None:
        manifest = json.loads((lint.DEFAULT_DIR / "manifest.json").read_text())
        self.assertLessEqual(set(manifest["homeRegions"]), set(self.config["regions"]))


def failed_check(product: str = "securityhub", **changes: Any) -> dict[str, Any]:
    """A finding as Security Hub sends it, in the form that AWS documents, with what must not be passed on."""
    one = {
        "ProductArn": f"arn:aws:securityhub:us-east-1::product/aws/{product}",
        "AwsAccountId": CORE,
        "Region": "us-east-1",
        "Compliance": {"Status": "FAILED", "SecurityControlId": "RDS.1"},
        "Severity": {"Label": "CRITICAL", "Original": "CRITICAL"},
        "RecordState": "ACTIVE",
        "Workflow": {"Status": "NEW"},
        "UpdatedAt": "2026-12-27T08:00:00.000Z",
        "Title": "RDS snapshot should be private",
        "Resources": [{"Type": "AwsRdsDbSnapshot", "Id": "arn:aws:rds:us-east-1:111111111111:snapshot:tenant-acme"}],
    }
    return {
        "source": "aws.securityhub",
        "detail-type": "Security Hub Findings - Imported",
        "account": SECURITY,
        "region": "eu-central-1",
        "detail": {"findings": [one | changes]},
    }


class SecurityHubTest(unittest.TestCase):
    config = json.loads((lint.DEFAULT_DIR / "security-hub.json").read_text())

    def test_which_checks_raise_the_alarm(self) -> None:
        pattern = render.check_pattern(self.config["severity"])
        self.assertTrue(rule_matches(pattern, failed_check()))
        for quiet in (
            failed_check(Severity={"Label": "HIGH"}),
            failed_check(Compliance={"Status": "PASSED", "SecurityControlId": "RDS.1"}),
            failed_check(Compliance={"Status": "WARNING", "SecurityControlId": "RDS.1"}),
            failed_check(RecordState="ARCHIVED"),
            failed_check(Workflow={"Status": "NOTIFIED"}),
            failed_check(Workflow={"Status": "SUPPRESSED"}),
            failed_check("guardduty"),
            failed_check() | {"source": "our.own"},
            failed_check() | {"detail-type": "Security Hub Findings - Custom Action"},
        ):
            self.assertFalse(rule_matches(pattern, quiet), quiet)

    def test_the_message_holds_nothing_about_resources(self) -> None:
        (one,), text = failed_check()["detail"]["findings"], self.config["message"]["text"]
        for name, path in self.config["message"]["paths"].items():
            value: Any = one
            for part in path.removeprefix("$.detail.findings[0].").split("."):
                value = value[part]
            text = text.replace(f"<{name}>", str(value))
        self.assertNotIn("<", text)
        for shown in ("RDS.1", "CRITICAL", CORE, "us-east-1", "2026-12-27"):
            self.assertIn(shown, text)
        for hidden in ("tenant-acme", "snapshot"):
            self.assertNotIn(hidden, text)

    def test_the_calls_of_the_modules_and_their_undoing_are_watched(self) -> None:
        for call in """CreateFindingAggregator UpdateFindingAggregator DeleteFindingAggregator UpdateOrganizationConfiguration
        CreateConfigurationPolicy UpdateConfigurationPolicy DeleteConfigurationPolicy StartConfigurationPolicyAssociation
        StartConfigurationPolicyDisassociation EnableOrganizationAdminAccount DisableOrganizationAdminAccount
        BatchDisableStandards BatchUpdateStandardsControlAssociations UpdateSecurityControl UpdateSecurityHubV2
        DisableSecurityHub DisableSecurityHubV2 DisassociateMembers DeleteMembers CreateAutomationRule CreateAggregatorV2
        EnableSecurityHub EnableSecurityHubV2
        EnableSecurityHubFeatureV2""".split():
            seen = fired(event(f"securityhub:{call}", account=SECURITY))
            self.assertTrue({"C-01", "C-01b"} & set(seen), call)
        for call in ("BatchUpdateFindings", "BatchUpdateFindingsV2"):
            for account in (CORE, MANAGEMENT):
                self.assertIn("C-01b", fired(event(f"securityhub:{call}", account=account)), (call, account))
            # Working on findings there is daily work.
            self.assertEqual(fired(event(f"securityhub:{call}", account=SECURITY)), set())
        for call in ("CreatePolicy", "AttachPolicy", "DetachPolicy", "UpdatePolicy", "DisablePolicyType"):
            self.assertIn("C-02", fired(event(f"organizations:{call}", account=MANAGEMENT)), call)


class LintTest(unittest.TestCase):
    def test_the_exception_for_the_security_account_is_exact(self) -> None:
        ours = {"recipientAccountId": ["${security_account_id}"]}
        rules = json.loads((lint.DEFAULT_DIR / "alarms.json").read_text())["alarms"]["C-01b"]["rules"]
        last = len(rules) - 1
        self.assertEqual(rules[last], lint.FINDINGS_CHANGED)
        for number, change in (
            (last, {"others_than": ["psc-core"]}),
            (last, {"not": ours | {"userIdentity.invokedBy": ["guardduty.amazonaws.com"]}}),
            (last, {"not": {"recipientAccountId": ["${management_account_id}"]}}),
            (last, {"not": {"recipientAccountId": ["${management_account_id}", "${security_account_id}"]}}),
            # No other rule may be blind in the security account.
            *((n, {"not": rules[n].get("not", {}) | ours}) for n in range(last) if "is" not in rules[n]),
        ):

            def apply(document: Any, number: int = number, change: Any = change) -> None:
                document["alarms"]["C-01b"]["rules"][number].update(change)

            self.assertTrue(self.changed("alarms", apply), (number, change))

    def test_security_hub_is_exact(self) -> None:
        changes: list[Callable[[Any], Any]] = [
            lambda d: d["standards"].pop(),
            lambda d: d["standards"].append("cis-aws-foundations-benchmark/v/5.0.0"),
            lambda d: d["switchedOff"].update({"S3.2": "Somebody found this check a nuisance."}),
            lambda d: d["switchedOff"].pop("KMS.5"),
            lambda d: d["switchedOff"].update({"KMS.5": "no"}),
            lambda d: d.update({"severity": "HIGH"}),
            lambda d: d.update({"globalRegion": "us-west-2"}),
            lambda d: d.pop("globalRegion"),
            lambda d: d["message"]["paths"].update({"resource": "$.detail.findings[0].Resources[0].Id"}),
            lambda d: d["message"]["paths"].update({"check": "$.detail.findings[0].Title"}),
            lambda d: d["message"].update({"text": "A check failed."}),
        ]
        for number, change in enumerate(changes):
            self.assertTrue(self.changed("security-hub", change), number)
        plans: list[Callable[[Any], Any]] = [
            lambda d: d["securityhub"]["hub_configurations"]["default"]["pricing_plan"].update(
                {"@@assign": "securityhub_essentials"}
            ),
            lambda d: d["securityhub"].pop("hub_configurations"),
            lambda d: d["securityhub"]["enable_in_regions"].update({"@@assign": ["ALL_SUPPORTED"]}),
            lambda d: d["securityhub"]["enable_in_regions"].pop("@@operators_allowed_for_child_policies"),
        ]
        for number, change in enumerate(plans):
            self.assertTrue(self.changed("security-hub-plan", change), number)

    def test_guardduty_is_exact(self) -> None:
        def off(document: Any) -> None:
            document["protections"]["S3_DATA_EVENTS"]["on"] = False

        changes: list[Callable[[Any], Any]] = [
            off,
            lambda d: d["regions"].remove("sa-east-1"),
            lambda d: d["regions"].append("me-central-1"),
            lambda d: d["protections"].pop("AI_PROTECTION"),
            lambda d: d["protections"].pop("AI_ANALYST"),
            lambda d: d["protections"]["AI_ANALYST"].pop("detectorOnly"),
            lambda d: d["protections"]["EBS_MALWARE_PROTECTION"].update({"on": True}),
            lambda d: d["protections"]["EBS_MALWARE_PROTECTION"].update({"on": 0}),
            lambda d: d["protections"]["RDS_LOGIN_EVENTS"]["parts"].update({"RDS_DATA_RISK": True}),
            lambda d: d["protections"]["RUNTIME_MONITORING"].pop("parts"),
            lambda d: d["protections"]["RUNTIME_MONITORING"].update({"why": "no"}),
            lambda d: d["protections"].update({"NEW": {"on": False, "why": "Something that AWS does not list."}}),
            lambda d: d.update({"minimumSeverity": 8}),
            lambda d: d["message"]["paths"].update({"title": "$.detail.title"}),
            lambda d: d["message"]["paths"].update({"type": "$.detail.title"}),
            lambda d: d["message"].update({"text": "A finding."}),
            lambda d: d["message"].update({"text": d["message"]["text"] + '"'}),
        ]
        for number, change in enumerate(changes):
            self.assertTrue(self.changed("guardduty", change), number)
        self.assertTrue(
            self.changed("ai-opt-out", lambda d: d["services"]["default"]["opt_out_policy"].update({"@@assign": "optIn"}))
        )
        self.assertTrue(self.changed("ai-opt-out", lambda d: d["services"].pop("@@operators_allowed_for_child_policies")))

    def test_the_repository_passes(self) -> None:
        self.assertEqual(lint.lint(lint.DEFAULT_DIR), [])

    def changed(self, name: str, change: Callable[[Any], Any]) -> list[str]:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp) / "detection"
            shutil.copytree(lint.DEFAULT_DIR, directory)
            file = directory / f"{name}.json"
            document = json.loads(file.read_text())
            change(document)
            file.write_text(json.dumps(document))
            return lint.lint(directory)

    def test_a_removed_name_is_noticed(self) -> None:
        """By the linter for what a rule or ALARMS.md asks for; the rest is our own addition."""
        kept = set()
        for alarm, body in json.loads((lint.DEFAULT_DIR / "alarms.json").read_text())["alarms"].items():
            for i, rule in enumerate(body["rules"]):
                for name in rule.get("names", []):
                    if len(rule["names"]) > 1:
                        found = self.changed(
                            "alarms", lambda d, a=alarm, i=i, n=name: d["alarms"][a]["rules"][i]["names"].remove(n)
                        )
                        if not found:
                            kept.add(f"{alarm} {name}")
        self.assertEqual(kept, OWN_ADDITIONS)

    def test_removed_rules_and_alarms_are_noticed(self) -> None:
        for alarm in lint.ALARM_IDS:
            self.assertTrue(self.changed("alarms", lambda d, a=alarm: d["alarms"].pop(a)), alarm)
        # A rule that sees one account only is no cover for the others.
        narrow = {"recipientAccountId": ["${log_archive_account_id}"]}
        self.assertTrue(self.changed("alarms", lambda d: d["alarms"]["C-01"]["rules"][0].update({"is": narrow})))
        for alarm, number in (("C-01", 0), ("C-02", 0), ("C-04", 0), ("C-06", 0), ("C-15", 0)):
            alone = self.changed("alarms", lambda d, a=alarm, n=number: d["alarms"][a]["rules"].pop(n))
            self.assertTrue(alone, alarm)

    def test_wrong_rules(self) -> None:
        for wrong in (
            {"names": ["StopLogging"], "extra": 1},
            {"names": []},
            {"names": ["B", "A"]},
            {"names": ["Stop*Logging"]},
            {"names": ['StopLogging") || ($.a = "b']},
            {"source": "cloudtrail"},
            {"changes": False},
            {"others_than": ["Admin"]},
            {"others_than": ["psc-*"]},
            {"is": {"a b": ["x"]}},
            {"is": {"eventName": ['x"']}},
            {"not": {"eventName": ["Delete*"]}},
            {"not": {"eventName": ["%Delete%"]}},
            {},
        ):
            self.assertTrue(lint.check_rule(wrong), wrong)

    def test_limits(self) -> None:
        self.assertTrue(
            self.changed("alarms", lambda d: d["alarms"]["C-13"]["rules"][0]["names"].extend(f"Z{i:030}" for i in range(20)))
        )
        many = [{"names": ["PurgeQueue"]}] * 60
        self.assertTrue(self.changed("alarms", lambda d: d["alarms"]["C-13"]["rules"].extend(many)))
        regex = [{"is": {"errorMessage": ["%a%"]}}] * 5
        self.assertTrue(self.changed("alarms", lambda d: d["alarms"]["S-03"]["rules"].extend(regex)))

    def test_policies_and_manifest(self) -> None:
        for name, change in (
            ("trail-role-trust", lambda d: d["Statement"][0].pop("Condition")),
            ("trail-role-trust", lambda d: d["Statement"][0].update(Principal={"Service": "*"})),
            ("trail-role-permissions", lambda d: d["Statement"][0].update(Resource="*")),
            ("topic", lambda d: d["Statement"].append(copy.deepcopy(d["Statement"][0]) | {"Principal": "*"})),
            ("manifest", lambda d: d["homeRegions"].append("eu-south-1")),
            ("manifest", lambda d: d["notCovered"].update({"cloudtrail:StopLogging": "for no good reason at all"})),
            ("manifest", lambda d: d["notCovered"].update({"ecr:UploadLayerPart": "short"})),
            ("manifest", lambda d: d["notCovered"].pop("ecr:UploadLayerPart")),
        ):
            self.assertTrue(self.changed(name, change), name)

    def test_role_names_come_from_the_other_policies(self) -> None:
        self.assertIn("psc-dlp-stage", {arn.rsplit("/", 1)[1] for arn in kms.TENANT_CRYPTO_USERS})


class RenderTest(unittest.TestCase):
    config = json.loads((lint.DEFAULT_DIR / "guardduty.json").read_text())

    def good(self, which: str) -> dict[str, Any]:
        document: dict[str, Any] = {name: render.filled(name) for name in render.POLICIES[which]}
        if which == "trail":
            return document | {"filters": dict(PATTERNS)}
        if which == "checks":
            hub = SecurityHubTest.config
            return {
                "pattern": json.dumps(render.check_pattern("CRITICAL")),
                "message": json.dumps(hub["message"]["text"]),
                "standards": [f"arn:aws:securityhub:eu-central-1::standards/{name}" for name in hub["standards"]],
                "off": sorted(hub["switchedOff"]),
                "linked": ["eu-north-1", "us-east-1"],
            }
        document["regions"] = list(self.config["regions"])
        if which == "guardduty":
            document["pattern"] = json.dumps(render.finding_pattern(7))
            document["message"] = json.dumps(self.config["message"]["text"])
            document["protections"] = {
                f"{region}/{name}": {
                    "region": region,
                    "name": name,
                    "on": name in ("S3_DATA_EVENTS", "EKS_AUDIT_LOGS", "RDS_LOGIN_EVENTS", "LAMBDA_NETWORK_LOGS"),
                    "parts": body.get("parts", {}),
                    "members": name != "AI_ANALYST",
                }
                for region in self.config["regions"]
                for name, body in self.config["protections"].items()
            }
        return document

    def test_equal_passes(self) -> None:
        self.assertEqual(
            {name for policies in render.POLICIES.values() for name in policies},
            {*lint.STATEMENTS, "ai-opt-out", "security-hub-plan"},
        )
        for which in render.POLICIES:
            self.assertEqual(render.problems(which, self.good(which)), [], which)

    def test_differences(self) -> None:
        malware = "eu-west-1/EBS_MALWARE_PROTECTION"
        changes: list[tuple[str, Callable[[Any], Any]]] = [
            ("trail", lambda d: d["filters"].pop("C-01-01")),
            ("trail", lambda d: d["filters"].update({"C-01-01": '{ ($.eventSource = "cloudtrail.amazonaws.com") }'})),
            ("trail", lambda d: d["filters"].update({"X-01-01": "{ }"})),
            ("trail", lambda d: d.update({"topic": d["topic"].replace(MANAGEMENT, CORE)})),
            ("guardduty", lambda d: d["regions"].pop()),
            ("guardduty", lambda d: d.update({"pattern": json.dumps(render.finding_pattern(9))})),
            ("guardduty", lambda d: d.update({"message": '"nothing"'})),
            ("guardduty", lambda d: d["protections"].pop(malware)),
            ("guardduty", lambda d: d["protections"][malware].update({"on": True})),
            ("guardduty", lambda d: d.update({"findings-topic": d["findings-topic"].replace(SECURITY, CORE)})),
            ("checks", lambda d: d.update({"pattern": json.dumps(render.check_pattern("HIGH"))})),
            ("checks", lambda d: d.update({"message": '"nothing"'})),
            ("checks", lambda d: d["standards"].pop()),
            ("checks", lambda d: d["off"].append("S3.2")),
            ("checks", lambda d: d["linked"].pop()),
            ("organisation", lambda d: d.update({"security-hub-plan": d["security-hub-plan"].replace('"securityhub"', '"x"')})),
            ("organisation", lambda d: d["regions"].pop()),
            ("organisation", lambda d: d.update({"ai-opt-out": d["ai-opt-out"].replace("optOut", "optIn")})),
        ]
        for number, (which, change) in enumerate(changes):
            document = self.good(which)
            change(document)
            self.assertTrue(render.problems(which, document), number)


class EvaluatorTest(unittest.TestCase):
    def test_syntax(self) -> None:
        for pattern, wanted in (
            ('{ ($.a = "x*") }', True),
            ('{ ($.a = "*yz") && ($.b.c IS FALSE) }', True),
            ('{ (($.z NOT EXISTS) || ($.z != "1")) && ($.a = %x.z%) }', True),
            ('{ ($.z != "1") }', False),
            ('{ ($.a != "xyz") }', False),
            ("{ ($.b.c IS TRUE) }", False),
        ):
            self.assertEqual(matches(pattern, {"a": "xyz", "b": {"c": False}}), wanted, pattern)
        for broken in (
            '($.a = "x")',
            '{ ($.a = "x" }',
            "{ ($.a = x) }",
            '{ ($.a = "x") ($.b = "y") }',
            '{ ($.a = "x") && ($.b = "y") || ($.c = "z") }',
        ):
            with self.assertRaises(ValueError, msg=broken):
                matches(broken, {"a": "x"})


# Names whose removal the linter does not notice: additions of ours, and those that another rule sees as well or that
# a similar name of another service hides, because ALARMS.md does not say the service. Shorten this list, never extend it unread.
OWN_ADDITIONS = {
    "C-01 DeleteConfigurationRecorder",
    "C-01 DeleteDeliveryChannel",
    "C-01 DeleteDetector",
    "C-01 DeleteResolverQueryLogConfig",
    "C-01 DeleteServiceLinkedConfigurationRecorder",
    "C-01 DisableOrganizationAdminAccount",
    "C-01 DisassociateResolverQueryLogConfig",
    "C-01 StopConfigurationRecorder",
    "C-01 StopMonitoringMembers",
    "C-01 UpdateDetector",
    "C-01b CreateAggregatorV2",
    "C-01b CreateFindingAggregator",
    "C-01b DeleteAlarms",
    "C-01b DeleteRule",
    "C-01b DeleteTopic",
    "C-01b Disable*",
    "C-01b DisableAlarmActions",
    "C-01b DisableRule",
    "C-01b EnableOrganizationAdminAccount",
    "C-01b PutAlarmMuteRule",
    "C-01b PutDataProtectionPolicy",
    "C-01b PutMetricAlarm",
    "C-01b PutPermission",
    "C-01b PutRule",
    "C-01b PutTargets",
    "C-01b RemovePermission",
    "C-01b Stop*",
    "C-01b StopMonitoringMembers",
    "C-01b Subscribe",
    "C-01b Unsubscribe",
    "C-01b UpdateEventBus",
    "C-03 CreateLink",
    "C-03 CreateSink",
    "C-03 DeleteLink",
    "C-03 DeleteSink",
    "C-03 PutSinkPolicy",
    "C-03 UpdateLink",
    "C-06 AssociateWorkloadIdentity*",
    "C-06 CreatePolicyVersion",
    "C-06 DeletePolicyVersion",
    "C-06 DisableWorkloadIdentity*",
    "C-06 DisassociateWorkloadIdentity*",
    "C-06 EnableWorkloadIdentity*",
    "C-06 SetDefaultPolicyVersion",
    "C-12 DeleteObjectVersion",
    "C-14 CreateService",
    "C-14 Delete*",
    "C-14 Disassociate*",
    "C-14 UpdateArchive",
    "C-14 UpdateService",
    "D-09 DeleteBlueGreenDeployment",
    "D-09 Failover*",
    "D-09 Promote*",
    "D-09 Reboot*",
    "D-09 Restore*",
    "S-07 DeleteAccountDataRetentionStorage",
    "S-07 DeleteModelInvocationLoggingConfiguration",
    "S-07 DeleteOrganizationDataRetentionStorage",
    "S-07 DeleteProjectDataRetentionStorage",
}

if __name__ == "__main__":
    unittest.main()
