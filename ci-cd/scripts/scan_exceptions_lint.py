#!/usr/bin/env python3
"""Checks the vulnerability scan's exceptions (ci-cd/trivyignore.yaml).

Trivy accepts an entry with only an id, which would hide that finding everywhere and for ever. Every
entry here must name one CVE, exact files, exact package versions, the decision that approved it, and an
expiry date at most 30 days after the day that decision was made (APPROVAL_DECISIONS.md). Only
vulnerabilities can be excepted. Trivy itself applies the expiry.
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


def problems(document: Any, decisions: str) -> list[str]:
    if not isinstance(document, dict) or set(document) != {"vulnerabilities"}:
        return ["only a 'vulnerabilities' list is allowed"]
    found: list[str] = []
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


def main() -> int:
    document = yaml.safe_load((ROOT / "ci-cd" / "trivyignore.yaml").read_text(encoding="utf-8"))
    decisions = (ROOT / "documentation" / "planning" / "APPROVAL_DECISIONS.md").read_text(encoding="utf-8")
    found = problems(document, decisions)
    for problem in found:
        print(f"scan exceptions: {problem}", file=sys.stderr)
    if not found:
        print(f"scan exceptions: {len(document['vulnerabilities'] or [])} approved, narrow and expiring")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
