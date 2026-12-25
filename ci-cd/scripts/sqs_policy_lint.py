#!/usr/bin/env python3
"""Queue policy linter for the evidence pipeline's queues (increment 1.7 I1, ADR-0010 amendment 8, TM-65).

Checks the reviewed templates under infrastructure/policies/sqs. QUEUES below says who may send to and
receive from each queue. The manifest repeats it for readers and other tools and must agree, so changing
access needs a change of this reviewed code. Every policy must consist of exactly the statements that
expected() builds: a missing, changed or extra one fails, because an extra condition narrows a Deny.

In the same account an IAM policy can allow access by itself, so the Deny statements, not the Allow
statements, limit who gets in.

It checks templates; sqs_render_check.py checks what the module makes of them. Neither replaces IAM Access
Analyzer, which needs an AWS account. Standard library only.
Usage: sqs_policy_lint.py [policy-dir]   (default: infrastructure/policies/sqs)
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any, NamedTuple

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402

DEFAULT_DIR = kms.ROOT / "infrastructure" / "policies" / "sqs"

QUEUE = "arn:aws:sqs:${region}:${core_account_id}:${queue}"
BUCKET = "arn:aws:s3:::${quarantine_bucket}"
ROLE = "arn:aws:iam::${core_account_id}:role/"
SCANNER = ROLE + "psc-scanner"
LAUNCHER = ROLE + "psc-parser-launcher"
DLP_STAGE = ROLE + "psc-dlp-stage"
DEPLOYER = ROLE + "psc-iac-deployer"
S3 = "s3.amazonaws.com"
VARIABLES = {"core_account_id", "quarantine_bucket", "queue", "region", "sqs_endpoint_ids"}

SEND = "sqs:SendMessage"
RECEIVE = ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility"]
ADMINISTRATION = [
    "sqs:AddPermission",
    "sqs:RemovePermission",
    "sqs:SetQueueAttributes",
    "sqs:DeleteQueue",
]
# Emptying a queue loses uploads; moving dead letters back needs an approved procedure first (ALARMS G-01).
NOBODY = ["sqs:PurgeQueue", "sqs:StartMessageMoveTask"]

# AWS quotas of a queue policy.
MAX_BYTES, MAX_STATEMENTS, MAX_ACTIONS, MAX_CONDITIONS = 8192, 20, 7, 10


class Access(NamedTuple):
    sender: str
    receiver: str | None


# No role holds both ends of a queue, so none can skip a stage or feed itself. A dead-letter
# queue takes messages from the stage that gives up on them, and from SQS itself after too many deliveries.
QUEUES = {
    "scan": Access(S3, SCANNER),
    "parse": Access(SCANNER, LAUNCHER),
    "dlp": Access(LAUNCHER, DLP_STAGE),
    "scan-dead": Access(SCANNER, None),
    "parse-dead": Access(LAUNCHER, None),
    "dlp-dead": Access(DLP_STAGE, None),
}


def statement(sid: str, effect: str, principal: Any, action: Any, condition: Any = None) -> dict[str, Any]:
    body = {"Sid": sid, "Effect": effect, "Principal": principal, "Action": action, "Resource": QUEUE}
    return body if condition is None else body | {"Condition": condition}


def expected(name: str) -> list[dict[str, Any]]:
    """The statements of one queue. A negated condition also matches when its key is missing."""
    sender, receiver = QUEUES[name]
    from_bucket = sender == S3
    if from_bucket:
        # Only AWS services send aws:SourceArn, so requests of roles and users never match the bucket.
        origin = {"ArnEquals": {"aws:SourceArn": BUCKET}, "StringEquals": {"aws:SourceAccount": "${core_account_id}"}}
        statements = [statement("QuarantineBucketEvents", "Allow", {"Service": S3}, SEND, origin)]
        others: dict[str, Any] = {"ArnNotEquals": {"aws:SourceArn": BUCKET}}
    else:
        statements = [statement("Sender", "Allow", {"AWS": sender}, SEND)]
        others = {"ArnNotEquals": {"aws:PrincipalArn": sender}}
    if receiver:
        statements.append(statement("Receiver", "Allow", {"AWS": receiver}, RECEIVE))
    statements.append(statement("SendingByOthers", "Deny", "*", SEND, others))
    if receiver:
        not_receiver = {"ArnNotEquals": {"aws:PrincipalArn": receiver}}
        statements.append(statement("ReceivingByOthers", "Deny", "*", RECEIVE, not_receiver))
    else:
        statements.append(statement("Receiving", "Deny", "*", RECEIVE))
    # S3 does not send through an endpoint of ours.
    inside = RECEIVE if from_bucket else [SEND, *RECEIVE]
    elsewhere = {"StringNotEquals": {"aws:SourceVpce": ["${sqs_endpoint_ids}"]}}
    return [
        *statements,
        statement("OutsideTheCellsEndpoints", "Deny", "*", inside, elsewhere),
        statement("PlaintextTransport", "Deny", "*", "sqs:*", {"Bool": {"aws:SecureTransport": "false"}}),
        statement("AdministrationByOthers", "Deny", "*", ADMINISTRATION, {"ArnNotEquals": {"aws:PrincipalArn": DEPLOYER}}),
        statement("PurgingAndMoving", "Deny", "*", NOBODY),
    ]


def quota_problems(policy: dict[str, Any]) -> list[str]:
    """AWS refuses a queue policy over these limits. Give the rendered policy, whose names are complete."""
    statements = policy.get("Statement", [])
    counts = {
        "bytes": (len(json.dumps(policy, separators=(",", ":")).encode()), MAX_BYTES),
        "statements": (len(statements), MAX_STATEMENTS),
        "actions in a statement": (max((len(kms.as_list(s.get("Action"))) for s in statements), default=0), MAX_ACTIONS),
        "conditions": (sum(len(keys) for s in statements for keys in s.get("Condition", {}).values()), MAX_CONDITIONS),
    }
    return [f"{count} {what}, AWS allows {limit}" for what, (count, limit) in counts.items() if count > limit]


def check_policy(name: str, policy: dict[str, Any]) -> list[str]:
    errors = [] if policy.get("Version") == "2012-10-17" else ["Version must be 2012-10-17"]
    if extra := sorted(set(policy) - {"Version", "Id", "Statement"}):
        errors.append(f"unexpected policy members {extra}")
    wanted = {s["Sid"]: s for s in expected(name)}
    seen: set[str] = set()
    for actual in kms.as_list(policy.get("Statement")):
        sid = actual.get("Sid")
        if not sid or sid in seen:
            errors.append(f"statement without a unique Sid: {sid!r}")
            continue
        seen.add(sid)
        if actual != wanted.get(sid):
            errors.append(f"{sid}: not one of the exact statements this queue must have")
    errors += [f"missing statement {sid}" for sid in wanted if sid not in seen]
    return errors + quota_problems(policy)


def lint(policy_dir: Path) -> list[str]:
    try:
        manifest = kms.load((policy_dir / "manifest.json").read_text(encoding="utf-8"))
    except kms.LintError as error:
        return [f"manifest: {error}"]
    if [spec["name"] for spec in manifest["queues"]] != list(QUEUES):
        return [f"manifest: the queues must be {list(QUEUES)}"]
    problems: list[str] = []
    if set(manifest["deploymentVariables"]) != VARIABLES:
        problems.append(f"manifest: deploymentVariables must be {sorted(VARIABLES)}")
    if unlisted := sorted(
        {p.name for p in policy_dir.glob("*.json")} - {"manifest.json", *(s["file"] for s in manifest["queues"])}
    ):
        problems.append(f"manifest: files not listed {unlisted}")
    for spec in manifest["queues"]:
        name = spec["name"]
        errors = []
        if Access(spec["sender"], spec["receiver"]) != QUEUES[name]:
            errors.append("sender or receiver differs from the reviewed table in sqs_policy_lint.py")
        text = (policy_dir / spec["file"]).read_text(encoding="utf-8")
        errors += [f"undeclared placeholder ${{{p}}}" for p in sorted(set(kms.PLACEHOLDER.findall(text)) - VARIABLES)]
        try:
            errors += check_policy(name, kms.load(text))
        except kms.LintError as error:
            errors.append(str(error))
        problems += [f"{name}: {error}" for error in errors]
    return problems


def main(argv: list[str]) -> int:
    problems = lint(Path(argv[1]) if len(argv) > 1 else DEFAULT_DIR)
    for problem in problems:
        print(f"sqs-policy: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"sqs-policy: {len(QUEUES)} queue policies pass")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
