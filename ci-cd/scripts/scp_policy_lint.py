#!/usr/bin/env python3
"""Linter for the service control policy of the CI account (ADR-0015 amendment 4, TM-25).

Checks the reviewed template under infrastructure/policies/scp. It must consist of exactly the statements that
expected() builds: a missing, changed or extra one fails, because an extra condition narrows a Deny. The role
names come from ecr_policy_lint.py, so this policy and the repository policies name the same roles.

An SCP grants nothing, and does not apply to the management account, to AWS's service-linked roles or to
principals of other accounts. The tenant-key guard is another SCP, checked by kms_policy_lint.py.

It checks the template; scp_render_check.py checks what the module makes of it. Only a test account shows
what AWS makes of it. Standard library only.
Usage: scp_policy_lint.py [policy-dir]   (default: infrastructure/policies/scp)
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import ecr_policy_lint as ecr  # noqa: E402
import kms_policy_lint as kms  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "scp"
FILE = "ci-account.json"
VARIABLES = {"ci_account_id", "registry_regions"}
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


def deny(sid: str, action: Any, condition: Any = None, resource: Any = "*") -> dict[str, Any]:
    body = {"Sid": sid, "Effect": "Deny", "Action": action, "Resource": resource}
    return body if condition is None else body | {"Condition": condition}


def expected() -> list[dict[str, Any]]:
    """The statements. A negated condition also matches when its key is missing."""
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


def check_policy(policy: dict[str, Any]) -> list[str]:
    errors = [] if policy.get("Version") == "2012-10-17" else ["Version must be 2012-10-17"]
    if extra := sorted(set(policy) - {"Version", "Statement"}):
        errors.append(f"unexpected policy members {extra}")
    wanted = {s["Sid"]: s for s in expected()}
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
    if files != {"manifest.json", FILE}:
        return [f"the files must be manifest.json and {FILE}, found {sorted(files)}"]
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
        text = (policy_dir / FILE).read_text(encoding="utf-8")
        policy = kms.load(text)
    except kms.LintError as error:
        return [str(error)]
    problems = []
    if manifest["policies"] != {"ci-account": FILE}:
        problems.append(f"manifest: policies must name only {FILE}")
    if set(manifest["deploymentVariables"]) != VARIABLES:
        problems.append(f"manifest: deploymentVariables must be {sorted(VARIABLES)}")
    problems += [f"undeclared placeholder ${{{p}}}" for p in sorted(set(kms.PLACEHOLDER.findall(text)) - VARIABLES)]
    return problems + check_policy(policy)


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"scp-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print("scp-policy: the SCP of the CI account passes")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
