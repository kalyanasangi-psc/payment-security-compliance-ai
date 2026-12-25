#!/usr/bin/env python3
"""S3 bucket policy linter for the evidence buckets (increment 1.7 I1, ADR-0010, SECURITY_ARCHITECTURE §3).

Checks the reviewed templates under infrastructure/policies/s3. Two layers:

1. Fixed rules in this file, which the manifest cannot relax: only GetObject, PutObject and DeleteObject
   are ever granted; the AI service has no access; the roles in FIXED_HOLDERS are the only ones for the most
   sensitive rights; nobody both reads quarantined originals and writes evidence; and every policy contains exactly the
   Deny statements that expected_denies() builds. A missing, changed or extra Deny fails, because an
   extra condition narrows it.
2. The manifest's grants: who may do what in each bucket. The Allow statements must say exactly that, and
   so must the principals the Deny statements exempt. In the same account an IAM policy can allow access
   by itself, so the Deny statements, not the Allow statements, limit who gets in.

Every role that writes or reads must also hold the matching right on the bucket's key, according to
infrastructure/policies/kms/manifest.json.

It checks templates; s3_render_check.py checks what the module makes of them. Neither replaces IAM Access
Analyzer, which needs an AWS account. Standard library only.
Usage: s3_policy_lint.py [policy-dir]   (default: infrastructure/policies/s3)
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "s3"

BUCKET = "arn:aws:s3:::${bucket}"
OBJECTS = BUCKET + "/*"
READ, WRITE, DELETE = "s3:GetObject", "s3:PutObject", "s3:DeleteObject"
ACTIONS = {READ, WRITE, DELETE}
ROLE = "arn:aws:iam::${core_account_id}:role/"
DLP_STAGE = ROLE + "psc-dlp-stage"
SCANNER = ROLE + "psc-scanner"
LAUNCHER = ROLE + "psc-parser-launcher"
SWEEPER = ROLE + "psc-sweeper"
# Changing one of these needs a change of this reviewed code, not only of the manifest.
FIXED_HOLDERS = {
    ("quarantine", WRITE): [ROLE + "psc-upload"],
    ("quarantine", READ): [SCANNER, LAUNCHER],
    ("quarantine", DELETE): [SCANNER, LAUNCHER, DLP_STAGE, SWEEPER],
    ("intermediate", WRITE): [LAUNCHER],
    ("intermediate", DELETE): [LAUNCHER, DLP_STAGE, SWEEPER],
    ("intermediate", READ): [LAUNCHER, DLP_STAGE],
    ("evidence", WRITE): [DLP_STAGE],
    ("evidence", DELETE): [DLP_STAGE],
}
# The IaC roles read the bucket itself: HeadBucket needs ListBucket. Deploy role, and plan role for drift.
IAC_ROLES = [ROLE + "psc-iac-deployer", ROLE + "psc-iac-plan"]
# Tenant keys are multi-Region keys; no other key of this kind exists in the account.
TENANT_KEYS = "arn:aws:kms:${region}:${core_account_id}:key/mrk-*"
VARIABLES = {"bucket", "core_account_id", "region", "quarantine_key_arn", "s3_endpoint_ids"}
# The only names parser output may have; the sweeper deletes exactly these (ADR-0010 amendment 10).
OUTPUT_NAMES = [f"{BUCKET}/*/*/parsed-{n:02d}" for n in range(1, 17)]
SSE = "s3:x-amz-server-side-encryption"
SSE_KEY = SSE + "-aws-kms-key-id"
SSE_C = SSE + "-customer-algorithm"

# Per bucket: the key in policies/kms, uploads only through the cell's endpoints, overwrites refused.
BUCKETS: dict[str, dict[str, Any]] = {
    "quarantine": {"key": "quarantine", "private": False, "createOnly": False},
    "intermediate": {"key": "quarantine", "private": True, "createOnly": True},
    "evidence": {"key": "tenant", "private": True, "createOnly": True},
}


def deny(action: Any, resource: Any, condition: Any = None, *, others: bool = False) -> dict[str, Any]:
    statement = {"Effect": "Deny", "Principal": "*", "NotAction" if others else "Action": action, "Resource": resource}
    return statement if condition is None else statement | {"Condition": condition}


def expected_denies(name: str, holders: dict[str, list[str]]) -> dict[str, dict[str, Any]]:
    """The Deny statements of one bucket by Sid. A negated condition also matches when its key is missing."""
    rules = BUCKETS[name]
    denies = {
        "PlaintextTransport": deny("s3:*", [BUCKET, OBJECTS], {"Bool": {"aws:SecureTransport": "false"}}),
        "OldTls": deny("s3:*", [BUCKET, OBJECTS], {"NumericLessThan": {"s3:TlsVersion": "1.2"}}),
        "WritesByOthers": deny(WRITE, OBJECTS, {"ArnNotEquals": {"aws:PrincipalArn": holders[WRITE]}}),
        "ReadsByOthers": deny(READ, OBJECTS, {"ArnNotEquals": {"aws:PrincipalArn": holders[READ]}}),
        "DeletesByOthers": deny(DELETE, OBJECTS, {"ArnNotEquals": {"aws:PrincipalArn": holders[DELETE]}}),
        # Versions, tags, ACLs, replication and everything S3 adds later: nobody.
        "EveryOtherObjectAction": deny([READ, WRITE, DELETE], OBJECTS, others=True),
        "Listing": deny(
            ["s3:ListBucket", "s3:ListBucketVersions", "s3:ListBucketMultipartUploads"],
            BUCKET,
            {"ArnNotEquals": {"aws:PrincipalArn": IAC_ROLES}},
        ),
    }
    if rules["key"] == "tenant":
        denies |= {
            "WritesWithoutKms": deny(WRITE, OBJECTS, {"StringNotEquals": {SSE: "aws:kms"}}),
            "WritesWithoutTenantKey": deny(WRITE, OBJECTS, {"ArnNotLike": {SSE_KEY: TENANT_KEYS}}),
        }
    else:
        # No header means the bucket's default key, which is right. kms without a key means AWS's own key.
        denies |= {
            "WritesWithAnotherEncryption": deny(WRITE, OBJECTS, {"StringNotEquals": {SSE: "aws:kms"}, "Null": {SSE: "false"}}),
            "WritesWithAnotherKey": deny(
                WRITE, OBJECTS, {"ArnNotEquals": {SSE_KEY: "${quarantine_key_arn}"}, "Null": {SSE: "false"}}
            ),
            "WritesWithCustomerKeys": deny(WRITE, OBJECTS, {"Null": {SSE_C: "false"}}),
        }
    elsewhere = {"StringNotEquals": {"aws:SourceVpce": ["${s3_endpoint_ids}"]}}
    if rules["private"]:
        denies["OutsideTheCellsEndpoints"] = deny("s3:*", OBJECTS, elsewhere)
    else:  # browsers upload from outside; nothing else may happen there
        denies["OutsideTheCellsEndpointsExceptUploads"] = deny(WRITE, OBJECTS, elsewhere, others=True)
    if name == "intermediate":
        denies["OtherNames"] = {"Effect": "Deny", "Principal": "*", "Action": WRITE, "NotResource": OUTPUT_NAMES}
    if rules["createOnly"]:
        denies["Overwrites"] = deny(WRITE, OBJECTS, {"Null": {"s3:if-none-match": "true"}})
    return denies


def grants_of(spec: dict[str, Any]) -> tuple[dict[str, list[str]], list[str]]:
    """Roles by action, in manifest order, and what is wrong with the grants."""
    holders: dict[str, list[str]] = {READ: [], WRITE: [], DELETE: []}
    errors: list[str] = []
    for grant in spec["grants"]:
        principal = grant["principal"]
        match = kms.ROLE_ARN.match(principal)
        if not match or match.group(1) != "core_account_id" or match.group(2) in kms.FORBIDDEN_ROLES:
            errors.append(f"grant to {principal!r} is not allowed")
        for action in grant["actions"]:
            if action not in ACTIONS:
                errors.append(f"{action!r} is never granted")
            elif principal in holders[action]:
                errors.append(f"{principal} is granted {action} twice")
            else:
                holders[action].append(principal)
    errors += [f"nobody holds {action}" for action, roles in holders.items() if not roles]
    return holders, errors


def check_bucket(name: str, policy: dict[str, Any], holders: dict[str, list[str]]) -> list[str]:
    errors = [] if policy.get("Version") == "2012-10-17" else ["Version must be 2012-10-17"]
    if extra := sorted(set(policy) - {"Version", "Id", "Statement"}):
        errors.append(f"unexpected policy members {extra}")
    expected = expected_denies(name, holders)
    seen: set[str] = set()
    allowed: dict[str, list[str]] = {READ: [], WRITE: [], DELETE: []}
    for statement in kms.as_list(policy.get("Statement")):
        sid = statement.get("Sid")
        if not sid or sid in seen:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        seen.add(sid)
        body = {key: value for key, value in statement.items() if key != "Sid"}
        if body.get("Effect") == "Deny":
            if body != expected.get(sid):
                errors.append(f"{sid}: not one of the exact Deny statements this bucket must have")
            continue
        if set(body) != {"Effect", "Principal", "Action", "Resource"} or body["Effect"] != "Allow":
            errors.append(f"{sid}: an Allow names Principal, Action and Resource, and nothing else")
            continue
        principals, problems = kms.principal_arns(body)
        errors += [f"{sid}: {problem}" for problem in problems]
        if body["Resource"] != OBJECTS:
            errors.append(f"{sid}: grants apply to the bucket's objects only")
        for action in kms.as_list(body["Action"]):
            if action in allowed:
                allowed[action] += principals
            else:
                errors.append(f"{sid}: {action!r} is never granted")
    errors += [f"missing Deny {sid}" for sid in expected if sid not in seen]
    for action, roles in allowed.items():
        if sorted(roles) != sorted(holders[action]):
            errors.append(f"{action} is allowed to {sorted(roles)}, but the manifest grants it to {sorted(holders[action])}")
    return errors


def check_access(holders: dict[str, dict[str, list[str]]], keys: dict[str, Any]) -> list[str]:
    """Rules across buckets, and against the key grants."""
    errors: list[str] = []
    for (bucket, action), roles in FIXED_HOLDERS.items():
        if holders[bucket][action] != roles:
            errors.append(f"{bucket}: {action} is only for {roles} (ADR-0010)")
    # It deletes what stuck uploads leave behind, without ever reading or writing (ADR-0010 amendment 10).
    for bucket, by_action in holders.items():
        for action, roles in by_action.items():
            if SWEEPER in roles and (action != DELETE or bucket == "evidence"):
                errors.append(f"{bucket}: {SWEEPER} may only delete, and never evidence")
    if both := set(holders["quarantine"][READ]) & set(holders["evidence"][WRITE]):
        errors.append(f"{sorted(both)} may read quarantined originals and write evidence (ADR-0010)")
    for bucket, by_action in holders.items():
        spec = next(key for key in keys["keys"] if key["name"] == BUCKETS[bucket]["key"])
        for action, right in ((READ, "kms:Decrypt"), (WRITE, "kms:GenerateDataKey")):
            for role in by_action[action]:
                grants = [grant for grant in spec["grants"] if grant["principal"] == role and right in grant["actions"]]
                if spec["class"] == "tenant":
                    grants = [grant for grant in grants if "evidence-object" in grant.get("purposes", [])]
                if not grants:
                    errors.append(f"{bucket}: {role} holds {action} but not {right} on the {spec['name']} key")
    return errors


def lint(policy_dir: Path, kms_dir: Path = kms.DEFAULT_DIR) -> list[str]:
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
        keys = kms.load((kms_dir / "manifest.json").read_text(encoding="utf-8"))
    except kms.LintError as error:
        return [f"manifest: {error}"]
    problems: list[str] = []
    if [spec["name"] for spec in manifest["buckets"]] != list(BUCKETS):
        return [f"manifest: the buckets must be {list(BUCKETS)}"]
    if set(manifest["deploymentVariables"]) != VARIABLES:
        problems.append(f"manifest: deploymentVariables must be {sorted(VARIABLES)}")
    by_bucket: dict[str, dict[str, list[str]]] = {}
    for spec in manifest["buckets"]:
        name = spec["name"]
        by_bucket[name], errors = grants_of(spec)
        text = (policy_dir / spec["file"]).read_text(encoding="utf-8")
        errors += [f"undeclared placeholder ${{{p}}}" for p in sorted(set(kms.PLACEHOLDER.findall(text)) - VARIABLES)]
        try:
            errors += check_bucket(name, kms.load(text), by_bucket[name])
        except kms.LintError as error:
            errors.append(str(error))
        problems += [f"{name}: {error}" for error in errors]
    return problems + check_access(by_bucket, keys)


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"s3-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"s3-policy: {len(BUCKETS)} bucket policies pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
