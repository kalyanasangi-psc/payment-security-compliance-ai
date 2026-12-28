#!/usr/bin/env python3
"""Policy linter for role and endpoint policies: the isolated parser tasks (ADR-0010 amendment 13), the audit
batcher (ADR-0017 amendment 6) and the job that sets up the database (ADR-0024 rev 6).

Checks the reviewed templates in infrastructure/policies/iam (the launcher's, the execution, the batcher's and the setup role) and
infrastructure/policies/endpoints (the ways out of the parsers' network). ROLES and ENDPOINTS below are the
reviewed statements. Every file must consist of exactly these, and the manifests must agree, so a wider
right needs a change of this reviewed code.

It checks templates; parser_render_check.py checks what the module makes of them. Neither replaces IAM
Access Analyzer, which needs an AWS account. Standard library only.
Usage: parser_policy_lint.py [policies-dir]   (default: infrastructure/policies)
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies"

ECS = "arn:aws:ecs:${region}:${core_account_id}"
ROLE = "arn:aws:iam::${core_account_id}:role/"
LAUNCHER, EXECUTION = ROLE + "psc-parser-launcher", ROLE + "psc-parser-execution"
IMAGE = "arn:aws:ecr:${region}:${registry_account_id}:repository/psc-parser"
PULL = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
THIS_CLUSTER = {"ArnEquals": {"ecs:cluster": f"{ECS}:cluster/${{name}}"}}
# A signed link acts as its signer, the launcher. A gateway endpoint takes the role as a condition only.
BY_LAUNCHER = {"ArnEquals": {"aws:PrincipalArn": LAUNCHER}}


def allow(sid: str, action: Any, resource: str | None = None, principal: Any = None, condition: Any = None) -> dict[str, Any]:
    body: dict[str, Any] = {"Sid": sid, "Effect": "Allow", "Action": action}
    return body | {
        key: value
        for key, value in (("Principal", principal), ("Resource", resource), ("Condition", condition))
        if value is not None
    }


ROLES: dict[str, list[dict[str, Any]]] = {
    "parser-launcher-trust.json": [
        allow(
            "LauncherPods",
            ["sts:AssumeRole", "sts:TagSession"],
            principal={"Service": "pods.eks.amazonaws.com"},
            condition={
                "StringEquals": {
                    "aws:RequestTag/eks-cluster-arn": "${eks_cluster_arn}",
                    "aws:RequestTag/kubernetes-namespace": "psc-evidence",
                    "aws:RequestTag/kubernetes-service-account": "parser-launcher",
                }
            },
        )
    ],
    "parser-launcher.json": [
        allow(
            "StartParserTasks",
            "ecs:RunTask",
            f"{ECS}:task-definition/${{name}}:*",
            condition=THIS_CLUSTER | {"StringNotEqualsIgnoreCase": {"ecs:enable-execute-command": "true"}},
        ),
        allow("WatchAndStopParserTasks", ["ecs:DescribeTasks", "ecs:StopTask"], f"{ECS}:task/${{name}}/*"),
        allow("ListParserTasks", "ecs:ListTasks", "*", condition=THIS_CLUSTER),
        allow(
            "TagNewParserTasks",
            "ecs:TagResource",
            f"{ECS}:task/${{name}}/*",
            condition={"StringEquals": {"ecs:CreateAction": "RunTask"}},
        ),
        # The only role it may give to a task. AWS cannot tell which use is meant, so a taken-over launcher could
        # also give it to the program, which could then pull this one image.
        allow(
            "PassTheExecutionRole",
            "iam:PassRole",
            EXECUTION,
            condition={"StringEquals": {"iam:PassedToService": "ecs-tasks.amazonaws.com"}},
        ),
    ],
    "parser-execution-trust.json": [allow("EcsTasks", "sts:AssumeRole", principal={"Service": "ecs-tasks.amazonaws.com"})],
    "parser-execution.json": [
        allow("SignInToTheRegistry", "ecr:GetAuthorizationToken", "*"),
        # A task started in any other network gets no image.
        allow("PullTheParserImage", PULL, IMAGE, condition={"StringEquals": {"aws:SourceVpc": "${parser_vpc_id}"}}),
    ],
    "audit-batcher-trust.json": [
        allow(
            "BatcherPods",
            ["sts:AssumeRole", "sts:TagSession"],
            principal={"Service": "pods.eks.amazonaws.com"},
            condition={
                "StringEquals": {
                    "aws:RequestTag/eks-cluster-arn": "${eks_cluster_arn}",
                    "aws:RequestTag/kubernetes-namespace": "psc-core",
                    "aws:RequestTag/kubernetes-service-account": "audit-batcher",
                }
            },
        )
    ],
    "audit-batcher.json": [
        # One database, by AWS's own id, which does not follow its name.
        allow(
            "LogInToTheBusinessDatabase",
            "rds-db:connect",
            "arn:aws:rds-db:${region}:${core_account_id}:dbuser:${database_resource_id}/psc_audit",
        ),
        allow("WriteAnchors", "s3:PutObject", "arn:aws:s3:::${anchor_bucket}/chains/*"),
        allow("ReadAnchors", "s3:GetObject", "arn:aws:s3:::${anchor_bucket}/*"),
        allow("ListAnchors", "s3:ListBucket", "arn:aws:s3:::${anchor_bucket}"),
    ],
    "database-setup-trust.json": [
        allow(
            "SetupPods",
            ["sts:AssumeRole", "sts:TagSession"],
            principal={"Service": "pods.eks.amazonaws.com"},
            condition={
                "StringEquals": {
                    "aws:RequestTag/eks-cluster-arn": "${eks_cluster_arn}",
                    "aws:RequestTag/kubernetes-namespace": "psc-core",
                    "aws:RequestTag/kubernetes-service-account": "database-setup",
                }
            },
        )
    ],
    # AWS keeps the password with a key of its own, which needs no right of ours.
    "database-setup.json": [allow("ReadTheEmergencyPassword", "secretsmanager:GetSecretValue", "${master_secret_arn}")],
}
ENDPOINTS: dict[str, list[dict[str, Any]]] = {
    "parser-s3.json": [
        allow("ReadUploadsWithTheLaunchersLinks", "s3:GetObject", "arn:aws:s3:::${quarantine_bucket}/*", "*", BY_LAUNCHER),
        allow("WriteOutputWithTheLaunchersLinks", "s3:PutObject", "arn:aws:s3:::${intermediate_bucket}/*", "*", BY_LAUNCHER),
        # AWS's own bucket; AWS signs these requests, so no principal of ours can be named.
        allow("ReadImageLayers", "s3:GetObject", "arn:aws:s3:::prod-${region}-starport-layer-bucket/*", "*"),
    ],
    "parser-ecr.json": [
        allow("SignInToTheRegistry", "ecr:GetAuthorizationToken", "*", {"AWS": EXECUTION}),
        allow("PullTheParserImage", PULL, IMAGE, {"AWS": EXECUTION}),
    ],
}
MANIFESTS: dict[str, Any] = {
    "iam": {
        "deploymentVariables": [
            *("anchor_bucket", "core_account_id", "database_resource_id", "eks_cluster_arn"),
            *("master_secret_arn", "name", "parser_vpc_id", "region", "registry_account_id"),
        ],
        "roles": [
            {"name": "psc-parser-launcher", "trust": "parser-launcher-trust.json", "permissions": "parser-launcher.json"},
            {"name": "psc-parser-execution", "trust": "parser-execution-trust.json", "permissions": "parser-execution.json"},
            {"name": "psc-audit-batcher", "trust": "audit-batcher-trust.json", "permissions": "audit-batcher.json"},
            {"name": "psc-database-setup", "trust": "database-setup-trust.json", "permissions": "database-setup.json"},
        ],
    },
    "endpoints": {
        "deploymentVariables": ["core_account_id", "intermediate_bucket", "quarantine_bucket", "region", "registry_account_id"],
        "endpoints": [
            {"service": "s3", "network": "parser", "file": "parser-s3.json"},
            {"service": "ecr.api", "network": "parser", "file": "parser-ecr.json"},
            {"service": "ecr.dkr", "network": "parser", "file": "parser-ecr.json"},
        ],
    },
}
POLICIES = {"iam": ROLES, "endpoints": ENDPOINTS}


def check_policy(expected: list[dict[str, Any]], policy: Any) -> list[str]:
    if not isinstance(policy, dict) or set(policy) != {"Version", "Statement"} or policy["Version"] != "2012-10-17":
        return ["must have exactly Version 2012-10-17 and Statement"]
    statements = kms.as_list(policy["Statement"])
    wanted = {s["Sid"]: s for s in expected}
    errors: list[str] = []
    seen: set[str] = set()
    for actual in statements:
        sid = actual.get("Sid")
        if not sid or sid in seen:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        seen.add(sid)
        if actual != wanted.get(sid):
            errors.append(f"{sid}: not one of the exact statements this policy must have")
    return errors + [f"missing statement {sid}" for sid in wanted if sid not in seen]


def lint(policies: Path) -> list[str]:
    problems: list[str] = []
    for kind, files in POLICIES.items():
        folder = policies / kind
        try:
            if kms.load((folder / "manifest.json").read_text(encoding="utf-8")) != MANIFESTS[kind]:
                problems.append(f"{kind}: the manifest differs from the reviewed one in parser_policy_lint.py")
        except (kms.LintError, ValueError, OSError) as error:
            problems.append(f"{kind}: manifest: {error}")
        if unlisted := sorted({str(p.relative_to(folder)) for p in folder.rglob("*")} - {"README.md", "manifest.json", *files}):
            problems.append(f"{kind}: files not listed {unlisted}")
        for name, expected in files.items():
            try:
                errors = check_policy(expected, kms.load((folder / name).read_text(encoding="utf-8")))
            except (kms.LintError, ValueError, OSError) as error:
                errors = [str(error)]
            problems += [f"{kind}/{name}: {error}" for error in errors]
    return problems


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"parser-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"parser-policy: {len(ROLES) + len(ENDPOINTS)} policies pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
