#!/usr/bin/env python3
"""Checks the security scan's exceptions (ci-cd/trivyignore.yaml).

Trivy accepts an entry with only an id, which would hide that finding everywhere and for ever. Every
entry here must name one CVE, exact files, exact package versions, the decision that approved it, and an
expiry date at most 30 days after the day that decision was made (APPROVAL_DECISIONS.md). Trivy itself
applies the expiry. Besides vulnerabilities, only the configuration findings written out below are excepted,
without expiry (D-25 to D-27). Ignore comments in infrastructure code would get around all this and are refused.
Needs PyYAML, from the AI service's locked environment, like k8s_policy_lint.py.
"""

from __future__ import annotations

import datetime as dt
import re
import sys
from pathlib import Path
from typing import Any

import yaml

ROOT = Path(__file__).resolve().parents[2]
FIELDS = {"id", "paths", "purls", "expired_at", "statement"}
MAX_DAYS = 30
# D-25: a lost key of ours would make the locked archive unreadable, so these two buckets use S3's own.
MISCONFIGURATIONS = [
    {
        "id": "AWS-0132",
        "paths": ["infrastructure/modules/audit-anchors/main.tf", "infrastructure/modules/trail-archive/main.tf"],
        "statement": "D-25: S3's own key, because a lost key would make the locked archive unreadable",
    },
    # D-26: the same archive, and a topic whose alarms a lost key would silence.
    {
        "id": "AWS-0015",
        "paths": ["infrastructure/modules/org-trail/main.tf"],
        "statement": "D-26: no key of ours on the trail, because a lost key would make the locked archive unreadable",
    },
    {
        "id": "AWS-0095",
        "paths": ["infrastructure/modules/org-trail/main.tf"],
        "statement": "D-26: no key of ours on the alarm topic, because a lost key would silence every alarm",
    },
    # D-27: the same for the topic of GuardDuty's findings.
    {
        "id": "AWS-0095",
        "paths": ["infrastructure/modules/guardduty/main.tf"],
        "statement": "D-27: no key of ours on the findings topic, because a lost key would silence its alarm",
    },
]
DECISIONS = [("AWS-0132", "D-25"), ("AWS-0015", "D-26"), ("AWS-0095", "D-26"), ("AWS-0095", "D-27")]
INLINE = re.compile(r"(?:trivy|tfsec):ignore", re.I)


def problems(document: Any, decisions: str) -> list[str]:
    if not isinstance(document, dict) or set(document) != {"vulnerabilities", "misconfigurations"}:
        return ["only the lists 'vulnerabilities' and 'misconfigurations' are allowed"]
    found: list[str] = []
    if document["misconfigurations"] != MISCONFIGURATIONS:
        found.append("misconfigurations: only those of D-25 to D-27, exactly as in scan_exceptions_lint.py")
    for finding, decision in DECISIONS:
        if not re.search(rf"^\| {decision} \|.*{finding}.*Approved \d{{4}}-\d{{2}}-\d{{2}}", decisions, re.M):
            found.append(f"misconfigurations: {finding} is not in {decision} of the decisions")
    for entry in document["vulnerabilities"] or []:
        if not isinstance(entry, dict) or set(entry) != FIELDS:
            found.append(f"{entry!r}: needs exactly {sorted(FIELDS)}")
            continue
        name = entry["id"]
        if not re.fullmatch(r"CVE-\d{4}-\d{4,}", str(name)):
            found.append(f"{name}: not one CVE")
        if not entry["paths"] or not all(re.fullmatch(r"[\w./-]+", str(p)) for p in entry["paths"]):
            found.append(f"{name}: paths must be exact files")
        if not entry["purls"] or not all(re.fullmatch(r"pkg:[^@*]+@[\w.+-]+", str(p)) for p in entry["purls"]):
            found.append(f"{name}: purls must name exact versions")
        decision = re.match(r"(D-\d+): ", str(entry["statement"]))
        row = re.search(rf"^\| {decision.group(1)} \|.*$", decisions, re.M) if decision else None
        approved = re.search(r"Approved (\d{4}-\d{2}-\d{2})", row.group(0)) if row else None
        if not approved or str(name) not in row.group(0):
            found.append(f"{name}: the statement must start with the approved decision that names it")
        elif type(entry["expired_at"]) is not dt.date:
            found.append(f"{name}: expired_at must be a date")
        elif entry["expired_at"] > dt.date.fromisoformat(approved.group(1)) + dt.timedelta(days=MAX_DAYS):
            found.append(f"{name}: expires more than {MAX_DAYS} days after its approval")
    return found


def inline(root: Path) -> list[str]:
    """Ignore comments in infrastructure code."""
    files = (p for p in sorted(root.rglob("*")) if p.is_file() and ".terraform" not in p.parts)
    return [
        f"{path.relative_to(root)}: ignore comment for the scanner"
        for path in files
        if INLINE.search(path.read_text(encoding="utf-8", errors="replace"))
    ]


def main() -> int:
    document = yaml.safe_load((ROOT / "ci-cd" / "trivyignore.yaml").read_text(encoding="utf-8"))
    decisions = (ROOT / "documentation" / "planning" / "APPROVAL_DECISIONS.md").read_text(encoding="utf-8")
    found = problems(document, decisions) + inline(ROOT / "infrastructure")
    for problem in found:
        print(f"scan exceptions: {problem}", file=sys.stderr)
    if not found:
        print(
            f"scan exceptions: {len(document['vulnerabilities'] or [])} approved, narrow and expiring; "
            f"{len(MISCONFIGURATIONS)} for configuration (D-25 to D-27)"
        )
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
