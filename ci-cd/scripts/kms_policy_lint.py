#!/usr/bin/env python3
"""KMS key policy linter (increment 1.7 L3, ADR-0030, SECURITY_ARCHITECTURE §3).

Checks the reviewed key policy templates under infrastructure/policies/kms before any IaC tool or
AWS account exists. Two layers:

1. Fixed invariants in this file, which the manifest cannot relax: the AI service role has no
   permission on any key; only the offboarding role may destroy or re-police a tenant key; tenant
   cryptographic grants carry one purpose bound by encryption context and the tenant binding, with
   kms:ViaService for S3 evidence objects and Secrets Manager secrets and a thread for checkpoints;
   service-key grants go through kms:ViaService; signing keys only Sign with a pinned algorithm on
   a digest; CreateGrant only for AWS resources; ReplicateKey only to the DR region with the tenant
   tag; and the tenant-key SCP is exactly the expected set of Deny statements.
2. The manifest's per-key allowlist ("grants"): every (principal ARN, action) in an Allow
   statement must be listed for that key.

Action names are matched case-insensitively against a closed table of KMS actions; wildcards
(* and ?) and unknown actions fail. Principals must be role ARNs in a declared account variable
(no literal account ids, no root, no wildcard). Duplicate JSON keys fail.

It does not replace IAM Access Analyzer policy validation, which needs an AWS account, and it
checks the templates, not the policies an IaC tool renders from them.
Usage: kms_policy_lint.py [policy-dir]   (default: infrastructure/policies/kms)
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DIR = ROOT / "infrastructure" / "policies" / "kms"

KMS_ACTIONS = {
    a.lower(): a
    for a in (
        "kms:CancelKeyDeletion kms:ConnectCustomKeyStore kms:CreateAlias kms:CreateCustomKeyStore kms:CreateGrant "
        "kms:CreateKey kms:Decrypt kms:DeleteAlias kms:DeleteCustomKeyStore kms:DeleteImportedKeyMaterial "
        "kms:DeriveSharedSecret kms:DescribeCustomKeyStores kms:DescribeKey kms:DisableKey kms:DisableKeyRotation "
        "kms:DisconnectCustomKeyStore kms:EnableKey kms:EnableKeyRotation kms:Encrypt kms:GenerateDataKey "
        "kms:GenerateDataKeyPair kms:GenerateDataKeyPairWithoutPlaintext kms:GenerateDataKeyWithoutPlaintext "
        "kms:GenerateMac kms:GenerateRandom kms:GetKeyPolicy kms:GetKeyRotationStatus kms:GetParametersForImport "
        "kms:GetPublicKey kms:ImportKeyMaterial kms:ListAliases kms:ListGrants kms:ListKeyPolicies kms:ListKeyRotations "
        "kms:ListKeys kms:ListResourceTags kms:ListRetirableGrants kms:PutKeyPolicy kms:ReEncryptFrom kms:ReEncryptTo "
        "kms:ReplicateKey kms:RetireGrant kms:RevokeGrant kms:RotateKeyOnDemand kms:ScheduleKeyDeletion kms:Sign "
        "kms:SynchronizeMultiRegionKey kms:TagResource kms:UntagResource kms:UpdateAlias kms:UpdateCustomKeyStore "
        "kms:UpdateKeyDescription kms:UpdatePrimaryRegion kms:Verify kms:VerifyMac"
    ).split()
}
CRYPTO_ACTIONS = {
    "kms:Encrypt",
    "kms:Decrypt",
    "kms:ReEncryptFrom",
    "kms:ReEncryptTo",
    "kms:GenerateDataKey",
    "kms:GenerateDataKeyWithoutPlaintext",
    "kms:GenerateDataKeyPair",
    "kms:GenerateDataKeyPairWithoutPlaintext",
    "kms:GenerateMac",
    "kms:VerifyMac",
    "kms:DeriveSharedSecret",
}
# Destroy or re-police any key: only the key's administrator (offboarding role for tenant keys).
DESTRUCTIVE = {
    "kms:ScheduleKeyDeletion",
    "kms:DisableKey",
    "kms:PutKeyPolicy",
    "kms:DeleteImportedKeyMaterial",
    "kms:DisableKeyRotation",
}
# On tenant keys the SCP guards these too: undoing a crypto-shred, key material, region moves,
# delegation through grants, and alias repointing.
TENANT_GUARDED = DESTRUCTIVE | {
    "kms:CancelKeyDeletion",
    "kms:ImportKeyMaterial",
    "kms:UpdatePrimaryRegion",
    "kms:CreateGrant",
    "kms:CreateAlias",
    "kms:UpdateAlias",
    "kms:DeleteAlias",
}
# Every platform signing key is P-256 (D-23); the manifest cannot choose another algorithm.
SIGNING_ALGORITHM = "ECDSA_SHA_256"
# Who may use the quarantine key (quarantine and intermediate buckets), and for what. Only the browser upload and
# the parser launcher write there (ADR-0010 amendment 12).
_CELL_ROLE = "arn:aws:iam::${core_account_id}:role/"
QUARANTINE_USERS = {
    _CELL_ROLE + "psc-upload": {"kms:GenerateDataKey", "kms:Decrypt"},
    _CELL_ROLE + "psc-parser-launcher": {"kms:GenerateDataKey", "kms:Decrypt"},
    _CELL_ROLE + "psc-scanner": {"kms:Decrypt"},
    _CELL_ROLE + "psc-dlp-stage": {"kms:Decrypt"},
}
SIGNING_USE = {"kms:Sign", "kms:GetPublicKey", "kms:DescribeKey"}
FORBIDDEN_ROLES = {"psc-ai-orchestrator"}
TENANT_TAG_KEY, TENANT_TAG_VALUE = "psc:key-class", "tenant"
OFFBOARDING = "arn:aws:iam::${core_account_id}:role/psc-tenant-offboarding"
# The only principals that may use tenant keys cryptographically (SCP backstop against IAM delegation).
TENANT_CRYPTO_USERS = ["arn:aws:iam::${core_account_id}:role/psc-core", "arn:aws:iam::${core_account_id}:role/psc-dlp-stage"]
KEY_ADMIN_ROLE = "psc-key-admin"
# Tenant-key purposes (ADR-0030 §1): required kms:ViaService service and extra context keys.
PURPOSES: dict[str, dict[str, Any]] = {
    "evidence-object": {"viaService": "s3"},
    "column": {},
    "trace": {},
    "checkpoint": {"context": ["thread"]},
    "secret": {"viaService": "secretsmanager", "secretArn": True},
}
ACCOUNT_VARIABLES = {"core_account_id", "testing_account_id", "ci_account_id", "pack_signing_account_id"}
PLACEHOLDER = re.compile(r"\$\{([^}]*)\}")
ROLE_ARN = re.compile(r"^arn:aws:iam::\$\{([a-z_]+)\}:role/([A-Za-z0-9+=,.@_-]+)$")
SAFE_VALUE = re.compile(r"^[A-Za-z0-9:/_.${}+=,@-]+$")


class LintError(Exception):
    pass


def as_list(value: Any) -> list[Any]:
    if value is None:
        return []
    return value if isinstance(value, list) else [value]


def strict_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    keys = [k for k, _ in pairs]
    duplicates = sorted({k for k in keys if keys.count(k) > 1})
    if duplicates:
        raise LintError(f"duplicate JSON keys {duplicates}")
    return dict(pairs)


def load(text: str) -> Any:
    return json.loads(text, object_pairs_hook=strict_object)


def fill(text: str, variables: dict[str, str]) -> str:
    """Replace ${name} for the key-level variables only; deployment variables stay as placeholders."""
    return PLACEHOLDER.sub(lambda m: variables.get(m.group(1), m.group(0)), text)


def canonical_actions(stmt: dict[str, Any]) -> tuple[list[str], list[str]]:
    actions, errors = [], []
    raw = as_list(stmt.get("Action"))
    if not raw:
        errors.append("missing Action")
    for a in raw:
        if not isinstance(a, str) or "*" in a or "?" in a:
            errors.append(f"wildcard or non-string action {a!r}")
        elif a.lower() not in KMS_ACTIONS:
            errors.append(f"unknown action {a!r}")
        else:
            actions.append(KMS_ACTIONS[a.lower()])
    return actions, errors


def principal_arns(stmt: dict[str, Any]) -> tuple[list[str], list[str]]:
    principal = stmt.get("Principal")
    if not isinstance(principal, dict) or set(principal) != {"AWS"}:
        return [], ["principal must be {'AWS': role ARN(s)}"]
    arns, errors = [], []
    for arn in as_list(principal["AWS"]):
        if not isinstance(arn, str) or "*" in arn or "?" in arn:
            errors.append(f"wildcard principal {arn!r}")
        elif arn.endswith(":root"):
            errors.append(f"account-root principal {arn!r} delegates the key to IAM")
        elif not (m := ROLE_ARN.match(arn)) or m.group(1) not in ACCOUNT_VARIABLES:
            errors.append(f"principal {arn!r} is not a role ARN in a declared account variable")
        elif m.group(2) in FORBIDDEN_ROLES:
            errors.append(f"role {m.group(2)} must have no permission on any key")
        else:
            arns.append(arn)
    return arns, errors


def cond(stmt: dict[str, Any], operator: str, key: str) -> Any:
    return stmt.get("Condition", {}).get(operator, {}).get(key)


def check_tenant_crypto(stmt: dict[str, Any], region: str, arns: list[str], purposes: dict[str, set[str]]) -> list[str]:
    purpose = cond(stmt, "StringEquals", "kms:EncryptionContext:purpose")
    errors: list[str] = []
    if purpose is None:
        secret_arn = cond(stmt, "StringLike", "kms:EncryptionContext:SecretARN")
        if not isinstance(secret_arn, str):
            return ["cryptographic grant without a kms:EncryptionContext:purpose condition"]
        prefix = f"arn:aws:secretsmanager:{region}:${{core_account_id}}:secret:psc/tenants/${{tenant_id}}/"
        if secret_arn != prefix + "*":
            errors.append(f"SecretARN condition {secret_arn!r} is not {prefix + '*'!r}")
        spec = PURPOSES["secret"]
        purpose = "secret"
    elif not isinstance(purpose, str) or purpose not in PURPOSES or "secretArn" in PURPOSES[purpose]:
        return [f"purpose {purpose!r} is not one value of {sorted(p for p in PURPOSES if p != 'secret')}"]
    else:
        if cond(stmt, "StringEquals", "kms:EncryptionContext:tenant") != "${tenant_id}":
            errors.append("purpose grant is not bound to kms:EncryptionContext:tenant = ${tenant_id}")
        spec = PURPOSES[purpose]
    service = spec.get("viaService")
    if service and cond(stmt, "StringEquals", "kms:ViaService") != f"{service}.{region}.amazonaws.com":
        errors.append(f"purpose requires kms:ViaService {service}.{region}.amazonaws.com")
    for key in spec.get("context", []):
        if cond(stmt, "Null", f"kms:EncryptionContext:{key}") != "false":
            errors.append(f"purpose requires the {key} encryption context (Null = false)")
    for arn in arns:
        if purpose not in purposes.get(arn, set()):
            errors.append(f"{arn} may not use purpose {purpose!r} (manifest grants)")
    return errors


def check_statement(
    stmt: dict[str, Any], spec: dict[str, Any], allowed: dict[str, set[str]], purposes: dict[str, set[str]]
) -> list[str]:
    if "NotAction" in stmt or "NotPrincipal" in stmt or "NotResource" in stmt:
        return ["NotAction/NotPrincipal/NotResource are not allowed"]
    if stmt.get("Effect") not in {"Allow", "Deny"}:
        return [f"Effect {stmt.get('Effect')!r} is neither Allow nor Deny"]
    if stmt.get("Effect") == "Deny":
        return []
    errors: list[str] = []
    if stmt.get("Resource") != "*":
        errors.append("a key policy resource must be '*' (this key)")
    actions, action_errors = canonical_actions(stmt)
    arns, principal_errors = principal_arns(stmt)
    errors += action_errors + principal_errors
    if action_errors or principal_errors:
        return errors
    for arn in arns:
        extra = sorted(set(actions) - allowed.get(arn, set()))
        if extra:
            errors.append(f"{arn} is not allowed {extra} on this key (manifest grants)")
    key_class = spec["class"]
    region = spec.get("vars", {}).get("region", "${region}")
    crypto = [a for a in actions if a in CRYPTO_ACTIONS]
    if crypto and len(crypto) != len(actions):
        errors.append("cryptographic and other actions must be in separate statements")
    guarded = TENANT_GUARDED if key_class == "tenant" else DESTRUCTIVE
    if key_class == "tenant" and set(actions) & guarded and arns != [OFFBOARDING]:
        errors.append(f"{sorted(set(actions) & guarded)} on a tenant key only for {OFFBOARDING}")
    if key_class != "tenant" and set(actions) & guarded and not all(is_key_admin(a) for a in arns):
        errors.append(f"{sorted(set(actions) & guarded)} only for a {KEY_ADMIN_ROLE} role")
    if key_class != "signing" and "kms:Sign" in actions:
        errors.append("kms:Sign only on a key of class signing")
    if "kms:CreateGrant" in actions and cond(stmt, "Bool", "kms:GrantIsForAWSResource") != "true":
        errors.append("kms:CreateGrant needs kms:GrantIsForAWSResource = true")
    # AWS sends this key with grant requests only, so any other action in the statement would never be allowed.
    if "kms:GrantIsForAWSResource" in json.dumps(stmt.get("Condition", {})) and set(actions) != {"kms:CreateGrant"}:
        errors.append("kms:GrantIsForAWSResource only in a statement of kms:CreateGrant alone")
    if "kms:ReplicateKey" in actions and (
        cond(stmt, "StringEquals", "kms:ReplicaRegion") != "${dr_region}"
        or cond(stmt, "StringEquals", f"aws:RequestTag/{TENANT_TAG_KEY}") != TENANT_TAG_VALUE
    ):
        errors.append("kms:ReplicateKey needs kms:ReplicaRegion = ${dr_region} and the tenant tag on the replica")
    if key_class == "tenant" and crypto:
        errors += check_tenant_crypto(stmt, region, arns, purposes)
    elif key_class == "service" and crypto:
        services = {f"{s}.{region}.amazonaws.com" for s in spec.get("viaServices", [])}
        if cond(stmt, "StringEquals", "kms:ViaService") not in services:
            errors.append(f"cryptographic grant without kms:ViaService in {sorted(services)}")
    elif key_class == "signing":
        extra = [a for a in actions if a not in SIGNING_USE and a not in DESTRUCTIVE and a not in KEY_ADMIN]
        if extra:
            errors.append(f"signing keys allow only Sign, GetPublicKey and key administration, not {extra}")
        if "kms:Sign" in actions:
            if cond(stmt, "StringEquals", "kms:SigningAlgorithm") != SIGNING_ALGORITHM:
                errors.append(f"kms:Sign needs the pinned kms:SigningAlgorithm {SIGNING_ALGORITHM}")
            if cond(stmt, "StringEquals", "kms:MessageType") != "DIGEST":
                errors.append("kms:Sign needs kms:MessageType = DIGEST")
    elif key_class not in {"tenant", "service", "signing"}:
        errors.append(f"unknown key class {key_class!r}")
    return errors


KEY_ADMIN = {
    "kms:DescribeKey",
    "kms:GetKeyPolicy",
    "kms:GetKeyRotationStatus",
    "kms:EnableKeyRotation",
    "kms:EnableKey",
    "kms:CancelKeyDeletion",
    "kms:ListResourceTags",
    "kms:CreateAlias",
    "kms:UpdateAlias",
}


def is_key_admin(arn: str) -> bool:
    match = ROLE_ARN.match(arn)
    return bool(match) and match.group(2) == KEY_ADMIN_ROLE


def check_key(spec: dict[str, Any], policy: dict[str, Any]) -> list[str]:
    allowed: dict[str, set[str]] = {}
    purposes: dict[str, set[str]] = {}
    errors: list[str] = []
    for grant in spec.get("grants", []):
        actions = {KMS_ACTIONS.get(str(a).lower(), str(a)) for a in grant["actions"]}
        principal = grant["principal"]
        match = ROLE_ARN.match(principal)
        if not match or match.group(2) in FORBIDDEN_ROLES:
            errors.append(f"manifest grant to {principal!r} is not allowed")
        if spec["class"] == "tenant" and actions & TENANT_GUARDED and principal != OFFBOARDING:
            errors.append(f"manifest grants tenant-guarded {sorted(actions & TENANT_GUARDED)} to {principal}")
        if spec["class"] != "tenant" and actions & DESTRUCTIVE and not is_key_admin(principal):
            errors.append(f"manifest grants destructive {sorted(actions & DESTRUCTIVE)} to {principal}, not a {KEY_ADMIN_ROLE}")
        unknown = sorted(set(grant.get("purposes", [])) - set(PURPOSES))
        if unknown:
            errors.append(f"manifest grant to {principal} names unknown purposes {unknown}")
        allowed.setdefault(principal, set()).update(actions)
        purposes.setdefault(principal, set()).update(grant.get("purposes", []))
    if spec["name"] == "quarantine":
        users = {arn: used for arn, actions in allowed.items() if (used := actions & CRYPTO_ACTIONS)}
        if users != QUARANTINE_USERS:
            wrong = sorted(a for a in users | QUARANTINE_USERS if users.get(a) != QUARANTINE_USERS.get(a))
            errors.append(f"the quarantine key's users are fixed in the linter; wrong for {wrong}")
    if policy.get("Version") != "2012-10-17":
        errors.append("Version must be 2012-10-17")
    sids: set[str] = set()
    managers: list[str] = []
    for stmt in as_list(policy.get("Statement")):
        sid = stmt.get("Sid")
        if not sid or sid in sids:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        sids.add(sid)
        problems = check_statement(stmt, spec, allowed, purposes)
        errors += [f"{sid}: {p}" for p in problems]
        if not problems and stmt.get("Effect") == "Allow" and "kms:PutKeyPolicy" in canonical_actions(stmt)[0]:
            managers += principal_arns(stmt)[0]
    if not managers:
        errors.append("no principal holds kms:PutKeyPolicy, so the key could not be managed")
    return errors


def expected_scp() -> list[dict[str, Any]]:
    tag = {f"aws:ResourceTag/{TENANT_TAG_KEY}": TENANT_TAG_VALUE}
    return [
        {
            "Action": TENANT_GUARDED,
            "Condition": {"StringEquals": tag, "ArnNotLike": {"aws:PrincipalArn": OFFBOARDING}},
        },
        {
            "Action": {"kms:ReplicateKey"},
            "Condition": {"StringEquals": tag, "StringNotEquals": {"kms:ReplicaRegion": "${dr_region}"}},
        },
        {
            "Action": {"kms:ReplicateKey"},
            "Condition": {"StringEquals": tag, "StringNotEquals": {f"aws:RequestTag/{TENANT_TAG_KEY}": TENANT_TAG_VALUE}},
        },
        {
            "Action": {"kms:TagResource", "kms:UntagResource"},
            "Condition": {"StringEquals": tag, "ForAnyValue:StringEquals": {"aws:TagKeys": [TENANT_TAG_KEY]}},
        },
        {
            "Action": CRYPTO_ACTIONS,
            "Condition": {"StringEquals": tag, "ArnNotLike": {"aws:PrincipalArn": TENANT_CRYPTO_USERS}},
        },
        *(
            {
                "Action": {"kms:*"},
                "Condition": {"StringEquals": tag, "ArnLike": {"aws:PrincipalArn": f"arn:aws:iam::*:role/{role}"}},
            }
            for role in sorted(FORBIDDEN_ROLES)
        ),
    ]


def check_scp(scp: dict[str, Any]) -> list[str]:
    """The SCP must contain exactly the expected Deny statements: any extra condition narrows a Deny."""
    errors: list[str] = [] if scp.get("Version") == "2012-10-17" else ["SCP: Version must be 2012-10-17"]
    actual = []
    for stmt in as_list(scp.get("Statement")):
        if (
            stmt.get("Effect") != "Deny"
            or stmt.get("Resource") != "*"
            or set(stmt) - {"Sid", "Effect", "Action", "Resource", "Condition"}
        ):
            errors.append(f"SCP: statement {stmt.get('Sid')!r} is not a plain Deny on Resource '*'")
            continue
        raw = as_list(stmt.get("Action"))
        actions = {a if a == "kms:*" else KMS_ACTIONS.get(str(a).lower(), f"?{a}") for a in raw}
        actual.append({"Action": actions, "Condition": stmt.get("Condition")})
    expected = expected_scp()
    for want in expected:
        if want not in actual:
            errors.append(f"SCP: missing the exact Deny of {sorted(want['Action'])} with condition {want['Condition']}")
    for got in actual:
        if got not in expected:
            errors.append(f"SCP: unexpected statement {sorted(got['Action'])} with condition {got['Condition']}")
    return errors


def lint(policy_dir: Path) -> list[str]:
    try:
        manifest = load((policy_dir / "manifest.json").read_text())
    except LintError as e:
        return [f"manifest: {e}"]
    declared = set(manifest["deploymentVariables"])
    problems: list[str] = []
    for spec in manifest["keys"]:
        name = spec["name"]
        variables = {k: str(v) for k, v in spec.get("vars", {}).items()}
        bad = sorted(k for k, v in variables.items() if not SAFE_VALUE.match(v))
        if bad:
            problems.append(f"{name}: unsafe variable values {bad}")
            continue
        text = fill((policy_dir / spec["file"]).read_text(), variables)
        unknown = sorted({m for m in PLACEHOLDER.findall(text) if m not in declared})
        problems += [f"{name}: undeclared placeholder ${{{u}}}" for u in unknown]
        try:
            policy = load(text)
        except LintError as e:
            problems.append(f"{name}: {e}")
            continue
        problems += [f"{name}: {e}" for e in check_key(spec, policy)]
    scp_text = (policy_dir / manifest["scp"]["file"]).read_text()
    problems += [
        f"scp: undeclared placeholder ${{{u}}}" for u in sorted({m for m in PLACEHOLDER.findall(scp_text) if m not in declared})
    ]
    try:
        problems += check_scp(load(scp_text))
    except LintError as e:
        problems.append(f"scp: {e}")
    return problems


def main(argv: list[str]) -> int:
    policy_dir = Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR
    problems = lint(policy_dir)
    for p in problems:
        print(f"kms-policy: {p}", file=sys.stderr)
    if problems:
        return 1
    count = len(load((policy_dir / "manifest.json").read_text())["keys"])
    print(f"kms-policy: {count} key policies and the tenant-key SCP pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
