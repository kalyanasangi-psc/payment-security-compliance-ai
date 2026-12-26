#!/usr/bin/env python3
"""Linter for the bucket policies of the log archive (ADR-0017 amendment 4): audit anchors and CloudTrail record.

Checks the reviewed templates under infrastructure/policies/log-archive. Each must consist of exactly the
statements that its function here builds: a missing, changed or extra one fails, because an extra condition
narrows a Deny and an extra Allow lets somebody in.

The writers of anchors live in another account, which the organisation rule of the log-archive account
(policies/scp) does not reach. So these policies, not that rule, stop them from overwriting.

It checks the templates; log_archive_render_check.py checks what the modules make of them. Only a test account
shows what AWS makes of them. Standard library only.
Usage: log_archive_policy_lint.py [policy-dir]   (default: infrastructure/policies/log-archive)
"""

from __future__ import annotations

import json
import sys
from collections.abc import Callable
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import s3_policy_lint as s3  # noqa: E402
from s3_policy_lint import BUCKET, OBJECTS, deny  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "log-archive"
MAX_BYTES = 20480  # AWS's limit for a bucket policy

READ, READ_VERSION, WRITE = "s3:GetObject", "s3:GetObjectVersion", "s3:PutObject"
READ_LOCK = "s3:GetObjectRetention"  # until when an object is locked; it changes nothing
CLASS = "s3:x-amz-storage-class"
LIST, LIST_VERSIONS, LIST_UPLOADS = "s3:ListBucket", "s3:ListBucketVersions", "s3:ListBucketMultipartUploads"

CORE = "arn:aws:iam::${core_account_id}:role/"
ARCHIVE = "arn:aws:iam::${log_archive_account_id}:role/"
BATCHER, RESTORE, VERIFIER = CORE + "psc-audit-batcher", CORE + "psc-audit-restore", ARCHIVE + "psc-audit-verifier"
IAC_ROLES = [ARCHIVE + "psc-iac-deployer", ARCHIVE + "psc-iac-plan"]

UUID = "-".join("?" * n for n in (8, 4, 4, 4, 12))
CHAINS, RESTORES = f"{BUCKET}/chains/*", f"{BUCKET}/restores/*"
# The one file that the restore must not write: the verifier's report about it.
REPORT = f"{BUCKET}/restores/{UUID}/verification.json"
# The names of anchors (AnchorStore.java), of the first epoch and of a later one. The module fills ${epoch}.
ANCHOR_KEYS = {
    "first": [f"chains/platform/{'?' * 12}.json", f"chains/tenant:{UUID}/{'?' * 12}.json"],
    "later": [f"chains/platform/${{epoch}}/{'?' * 12}.json", f"chains/tenant:{UUID}/${{epoch}}/{'?' * 12}.json"],
}

CLOUDTRAIL = {"Service": "cloudtrail.amazonaws.com"}
OUR_TRAIL = {"aws:SourceArn": "${trail_arn}"}
TRAIL_PATHS = [f"{BUCKET}/AWSLogs/${{management_account_id}}/*", f"{BUCKET}/AWSLogs/${{organization_id}}/*"]


def allow(principal: Any, action: Any, resource: Any, condition: Any = None) -> dict[str, Any]:
    who = principal if isinstance(principal, dict) else {"AWS": principal}
    statement = {"Effect": "Allow", "Principal": who, "Action": action, "Resource": resource}
    return statement if condition is None else statement | {"Condition": condition}


def others(*roles: str) -> dict[str, Any]:
    """Everybody except these roles. A negated condition also matches when its key is missing."""
    return {"ArnNotEquals": {"aws:PrincipalArn": list(roles)}}


def outside(resources: list[str], condition: Any = None) -> dict[str, Any]:
    """Refuses writes to every other name."""
    statement = {"Effect": "Deny", "Principal": "*", "Action": WRITE, "NotResource": resources}
    return statement if condition is None else statement | {"Condition": condition}


def transport() -> dict[str, dict[str, Any]]:
    return {
        "PlaintextTransport": deny("s3:*", [BUCKET, OBJECTS], {"Bool": {"aws:SecureTransport": "false"}}),
        "OldTls": deny("s3:*", [BUCKET, OBJECTS], {"NumericLessThan": {"s3:TlsVersion": "1.2"}}),
    }


def anchors() -> dict[str, dict[str, Any]]:
    """The audit anchors of one cell."""
    return {
        "Batcher": allow(BATCHER, WRITE, CHAINS),
        "Restore": allow(RESTORE, WRITE, RESTORES),
        "Verifier": allow(VERIFIER, WRITE, REPORT),
        "Readers": allow([BATCHER, RESTORE, VERIFIER], READ, OBJECTS),
        # Without the right to list, S3 answers 403 instead of 404 for an anchor that does not exist yet.
        "Listing": allow([BATCHER, RESTORE, VERIFIER], LIST, BUCKET),
        "OldVersions": allow([RESTORE, VERIFIER], READ_VERSION, OBJECTS),
        "VersionListing": allow([RESTORE, VERIFIER], LIST_VERSIONS, BUCKET),
        "Locks": allow(VERIFIER, READ_LOCK, OBJECTS),
        **transport(),
        "AnchorsByOthers": deny(WRITE, CHAINS, others(BATCHER)),
        "RestoreRecordsByOthers": deny(WRITE, RESTORES, others(RESTORE, VERIFIER)),
        "ReportsByOthers": deny(WRITE, REPORT, others(VERIFIER)),
        "VerifierWritesOnlyReports": outside([REPORT], {"ArnEquals": {"aws:PrincipalArn": VERIFIER}}),
        # The anchors of the current epoch, and the restore records. After a restore only the records are left
        # (ADR-0017 amendment 2, point 8 step 3).
        "OutsideTheCurrentEpoch": outside(["${writable_objects}"]),
        "Overwrites": deny(WRITE, OBJECTS, {"Null": {"s3:if-none-match": "true"}}),
        # S3's own key: a lost or destroyed key would make locked objects unreadable.
        "WritesWithAnotherEncryption": deny(WRITE, OBJECTS, {"StringNotEquals": {s3.SSE: "AES256"}, "Null": {s3.SSE: "false"}}),
        "WritesWithCustomerKeys": deny(WRITE, OBJECTS, {"Null": {s3.SSE_C: "false"}}),
        # Nobody may bring an object back from an archive class, and its name would be taken.
        "WritesToAnotherStorageClass": deny(WRITE, OBJECTS, {"StringNotEquals": {CLASS: "STANDARD"}, "Null": {CLASS: "false"}}),
        "ReadsByOthers": deny(READ, OBJECTS, others(BATCHER, RESTORE, VERIFIER)),
        "LocksReadByOthers": deny(READ_LOCK, OBJECTS, others(VERIFIER)),
        "OldVersionsByOthers": deny(READ_VERSION, OBJECTS, others(RESTORE, VERIFIER)),
        # Deleting, setting locks, tags, ACLs and everything S3 adds later: nobody.
        "EveryOtherObjectAction": s3.deny([READ, READ_VERSION, READ_LOCK, WRITE], OBJECTS, others=True),
        "ListingByOthers": deny(LIST, BUCKET, others(BATCHER, RESTORE, VERIFIER, *IAC_ROLES)),
        "VersionListingByOthers": deny(LIST_VERSIONS, BUCKET, others(RESTORE, VERIFIER, *IAC_ROLES)),
        "UploadListingByOthers": deny(LIST_UPLOADS, BUCKET, others(*IAC_ROLES)),
    }


def trail() -> dict[str, dict[str, Any]]:
    """The organisation's CloudTrail record.

    CloudTrail is not asked for a create-only write, because AWS does not say whether it sends one.
    """
    return {
        "TrailChecksBucket": allow(CLOUDTRAIL, "s3:GetBucketAcl", BUCKET, {"StringEquals": OUR_TRAIL}),
        "TrailWrites": allow(
            CLOUDTRAIL, WRITE, TRAIL_PATHS, {"StringEquals": {"s3:x-amz-acl": "bucket-owner-full-control"} | OUR_TRAIL}
        ),
        "Verifier": allow(VERIFIER, [READ, READ_VERSION, READ_LOCK], OBJECTS),
        "VerifierLists": allow(VERIFIER, [LIST, LIST_VERSIONS], BUCKET),
        **transport(),
        # Only AWS services send a source; a caller of ours has none, so this refuses it.
        "WritesByOthers": deny(WRITE, OBJECTS, {"StringNotEquals": OUR_TRAIL}),
        "OtherPaths": outside(TRAIL_PATHS),
        "ReadsByOthers": deny([READ, READ_VERSION, READ_LOCK], OBJECTS, others(VERIFIER)),
        "EveryOtherObjectAction": s3.deny([READ, READ_VERSION, READ_LOCK, WRITE], OBJECTS, others=True),
        "ListingByOthers": deny([LIST, LIST_VERSIONS], BUCKET, others(VERIFIER, *IAC_ROLES)),
        "UploadListingByOthers": deny(LIST_UPLOADS, BUCKET, others(*IAC_ROLES)),
    }


# Name: the statements, and the placeholders the template may use. The file is <name>-bucket.json.
POLICIES: dict[str, tuple[Callable[[], dict[str, dict[str, Any]]], set[str]]] = {
    "anchors": (anchors, {"bucket", "core_account_id", "log_archive_account_id", "writable_objects"}),
    "trail": (trail, {"bucket", "log_archive_account_id", "management_account_id", "organization_id", "trail_arn"}),
}


def check_policy(name: str, policy: dict[str, Any]) -> list[str]:
    errors = [] if policy.get("Version") == "2012-10-17" else ["Version must be 2012-10-17"]
    if extra := sorted(set(policy) - {"Version", "Id", "Statement"}):
        errors.append(f"unexpected policy members {extra}")
    wanted = POLICIES[name][0]()
    seen: set[str] = set()
    for actual in kms.as_list(policy.get("Statement")):
        sid = actual.get("Sid")
        if not sid or sid in seen:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        seen.add(sid)
        if {key: value for key, value in actual.items() if key != "Sid"} != wanted.get(sid):
            errors.append(f"{sid}: not one of the exact statements this policy must have")
    errors += [f"missing statement {sid}" for sid in wanted if sid not in seen]
    if (size := len(json.dumps(policy, separators=(",", ":")).encode())) > MAX_BYTES:
        errors.append(f"{size} bytes, more than AWS's limit of {MAX_BYTES}")
    return errors


def lint(policy_dir: Path) -> list[str]:
    files = {p.name for p in policy_dir.glob("*.json")}
    wanted = {"manifest.json", *(f"{name}-bucket.json" for name in POLICIES)}
    if files != wanted:
        return [f"the files must be {sorted(wanted)}, found {sorted(files)}"]
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
    except kms.LintError as error:
        return [f"manifest: {error}"]
    problems = []
    if manifest.get("policies") != {name: sorted(variables) for name, (_, variables) in POLICIES.items()}:
        problems.append("manifest: policies and their placeholders differ from log_archive_policy_lint.py")
    if manifest.get("anchorKeys") != ANCHOR_KEYS:
        problems.append("manifest: anchorKeys differ from log_archive_policy_lint.py")
    for name, (_, variables) in POLICIES.items():
        text = (policy_dir / f"{name}-bucket.json").read_text(encoding="utf-8")
        errors = [f"undeclared placeholder ${{{p}}}" for p in sorted(set(kms.PLACEHOLDER.findall(text)) - variables)]
        try:
            errors += check_policy(name, kms.load(text))
        except kms.LintError as error:
            errors.append(str(error))
        problems += [f"{name}: {error}" for error in errors]
    return problems


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"log-archive-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"log-archive-policy: {len(POLICIES)} bucket policies pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
