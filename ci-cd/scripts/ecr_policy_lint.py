#!/usr/bin/env python3
"""Repository policy linter for the container registry (ADR-0015 amendment 3, TM-25).

Checks the reviewed templates under infrastructure/policies/ecr. PULLERS below says which role may pull each
repository. The manifest repeats it for readers and for the module and must agree, so changing access needs a
change of this reviewed code. Every policy must consist of exactly the statements that expected() builds: a
missing, changed or extra one fails, because an extra condition narrows a Deny.

In the registry's own account an IAM policy can allow access by itself, so the Deny statements, not the
Allow statements, limit who writes.

It checks templates; ecr_render_check.py checks what the module makes of them. Neither replaces IAM Access
Analyzer, which needs an AWS account. Standard library only.
Usage: ecr_policy_lint.py [policy-dir]   (default: infrastructure/policies/ecr)
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "ecr"

# Repository: the role in each core account that pulls it.
PULLERS = {"psc-parser": "psc-parser-execution"}
# The registry's home region takes the pushes; a copy takes nothing but AWS's replication.
KINDS = {"home": "repository.json", "copy": "replica.json"}

CI = "arn:aws:iam::${ci_account_id}:role/"
WRITERS = [CI + "psc-ci-image-pusher", CI + "psc-ci-image-signer"]
DEPLOYER = CI + "psc-iac-deployer"
VARIABLES = {"ci_account_id", "core_account_roots", "puller_role_arns"}

PULL = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
PUSH = ["ecr:CompleteLayerUpload", "ecr:InitiateLayerUpload", "ecr:PutImage", "ecr:UploadLayerPart"]
# Other ways in than a push: replication from another region or account, and pull-through caches.
IMPORT = ["ecr:BatchImportUpstreamImage", "ecr:ReplicateImage"]
ADMINISTRATION = [
    "ecr:BatchDeleteImage",
    "ecr:DeleteLifecyclePolicy",
    "ecr:DeleteRepository",
    "ecr:DeleteRepositoryPolicy",
    "ecr:PutImageScanningConfiguration",
    "ecr:PutImageTagMutability",
    "ecr:PutLifecyclePolicy",
    "ecr:SetRepositoryPolicy",
    "ecr:UpdateImageStorageClass",
]


def statement(sid: str, effect: str, principal: Any, action: Any, condition: Any = None) -> dict[str, Any]:
    """Without Resource: a repository policy always means its own repository, and ECR does not take the member."""
    body = {"Sid": sid, "Effect": effect, "Principal": principal, "Action": action}
    return body if condition is None else body | {"Condition": condition}


def expected(kind: str) -> list[dict[str, Any]]:
    """The statements of one kind of repository. A negated condition also matches when its key is missing."""
    # The account is the principal, so that the policy can exist before the role does.
    puller = {"ArnEquals": {"aws:PrincipalArn": ["${puller_role_arns}"]}}
    statements = [statement("Pullers", "Allow", {"AWS": ["${core_account_roots}"]}, PULL, puller)]
    if kind == "home":
        statements += [
            statement("Writers", "Allow", {"AWS": "arn:aws:iam::${ci_account_id}:root"}, PULL + PUSH, _is(WRITERS)),
            statement("PushingByOthers", "Deny", "*", PUSH, _is_not(WRITERS)),
            statement("Importing", "Deny", "*", IMPORT),
        ]
    else:
        # Not ecr:ReplicateImage, which fills the copy.
        statements.append(statement("Pushing", "Deny", "*", ["ecr:BatchImportUpstreamImage", *PUSH]))
    return [*statements, statement("AdministrationByOthers", "Deny", "*", ADMINISTRATION, _is_not(DEPLOYER))]


def _is(roles: Any) -> dict[str, Any]:
    return {"ArnEquals": {"aws:PrincipalArn": roles}}


def _is_not(roles: Any) -> dict[str, Any]:
    return {"ArnNotEquals": {"aws:PrincipalArn": roles}}


def check_policy(kind: str, policy: dict[str, Any]) -> list[str]:
    errors = [] if policy.get("Version") == "2012-10-17" else ["Version must be 2012-10-17"]
    if extra := sorted(set(policy) - {"Version", "Statement"}):
        errors.append(f"unexpected policy members {extra}")
    wanted = {s["Sid"]: s for s in expected(kind)}
    seen: set[str] = set()
    for actual in kms.as_list(policy.get("Statement")):
        sid = actual.get("Sid")
        if not sid or sid in seen:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        seen.add(sid)
        if actual != wanted.get(sid):
            errors.append(f"{sid}: not one of the exact statements this repository must have")
    return errors + [f"missing statement {sid}" for sid in wanted if sid not in seen]


def lint(policy_dir: Path) -> list[str]:
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
    except kms.LintError as error:
        return [f"manifest: {error}"]
    problems: list[str] = []
    if manifest["repositories"] != PULLERS:
        problems.append("manifest: repositories differ from the reviewed table in ecr_policy_lint.py")
    # Replication selects by prefix, so it would also copy the longer name.
    problems += [f"{a} is the beginning of {b}" for a in PULLERS for b in PULLERS if a != b and b.startswith(a)]
    if manifest["policies"] != KINDS:
        problems.append(f"manifest: policies must be {KINDS}")
    if set(manifest["deploymentVariables"]) != VARIABLES:
        problems.append(f"manifest: deploymentVariables must be {sorted(VARIABLES)}")
    files = {p.name for p in policy_dir.glob("*.json")}
    if files != {"manifest.json", *KINDS.values()}:
        return [*problems, f"the files must be manifest.json and {sorted(KINDS.values())}, found {sorted(files)}"]
    for kind, file in KINDS.items():
        text = (policy_dir / file).read_text(encoding="utf-8")
        errors = [f"undeclared placeholder ${{{p}}}" for p in sorted(set(kms.PLACEHOLDER.findall(text)) - VARIABLES)]
        try:
            errors += check_policy(kind, kms.load(text))
        except kms.LintError as error:
            errors.append(str(error))
        problems += [f"{kind}: {error}" for error in errors]
    return problems


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"ecr-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"ecr-policy: {len(KINDS)} repository policies pass, for {len(PULLERS)} repository")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
