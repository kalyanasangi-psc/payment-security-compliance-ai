#!/usr/bin/env python3
"""Checks the filters and policies as modules/org-trail renders them (ADR-0013 amendment 2).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access, and fails
unless each filter equals the one detection_policy_lint.py builds from the reviewed rules, and each policy the
reviewed file with its placeholders filled here. The deploy pipeline must still check the real values
(infrastructure/README.md §4). Standard library only.
Usage, from the module: detection_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import detection_policy_lint as detection  # noqa: E402
import kms_policy_lint as kms  # noqa: E402

ARCHIVE, MANAGEMENT = "4" * 12, "5" * 12
REGION, ORGANIZATION, TRAIL = "eu-central-1", "o-a1b2c3d4e5", "psc-organisation"
INPUTS = {
    "environment": "prod",
    "region": REGION,
    "management_account_id": MANAGEMENT,
    "log_archive_account_id": ARCHIVE,
    "organization_id": ORGANIZATION,
    "trail_name": TRAIL,
    "bucket_name": "psc-prod-trail-eu-north-1-a1b2c3d4",
    "anchor_buckets": "[]",
    "evidence_buckets": "[]",
}
VALUES = {
    "log_archive_account_id": ARCHIVE,
    "log_group": "psc-organisation-trail",
    "management_account_id": MANAGEMENT,
    "organization_id": ORGANIZATION,
    "topic_arn": f"arn:aws:sns:{REGION}:{MANAGEMENT}:psc-alarms-p1-security",
    "trail_arn": f"arn:aws:cloudtrail:{REGION}:{MANAGEMENT}:trail/{TRAIL}",
    "trail_region": REGION,
}
EXPRESSION = (
    "jsonencode({ filters = { for n, f in local.filters : n => f.pattern }, trail-role-trust = local.role_trust, "
    "trail-role-permissions = local.role_permissions, topic = local.topic_policy })\n"
)


def filled(name: str) -> str:
    text = (detection.DEFAULT_DIR / f"{name}.json").read_text(encoding="utf-8")
    return kms.fill(text, {key: VALUES[key] for key in set(kms.PLACEHOLDER.findall(text))})


def problems(rendered: dict[str, Any]) -> list[str]:
    wanted = detection.filters(json.loads(filled("alarms"))["alarms"])
    actual = rendered["filters"]
    errors = [f"{name}: the filter differs from its rule" for name in sorted(wanted) if actual.get(name) != wanted[name]]
    errors += [f"{name}: a filter without a rule" for name in sorted(set(actual) - set(wanted))]
    for name in detection.STATEMENTS:
        if json.loads(rendered[name]) != json.loads(filled(name)):
            errors.append(f"{name}: differs from the reviewed policy")
    return errors


def render(command: list[str]) -> dict[str, Any]:
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in INPUTS.items())],
            input=EXPRESSION,
            capture_output=True,
            text=True,
            timeout=120,
            check=True,
        )
    # The console prints a quoted string that holds JSON.
    document: dict[str, Any] = json.loads(json.loads(result.stdout.strip().splitlines()[-1]))
    return document


def main(argv: list[str]) -> int:
    try:
        rendered = render(argv[1:])
        errors = problems(rendered)
    except (subprocess.SubprocessError, OSError, ValueError, LookupError, kms.LintError) as error:
        print(f"detection render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    for error in errors:
        print(f"detection render: {error}")
    if not errors:
        print(f"detection render: {len(rendered['filters'])} filters and {len(detection.STATEMENTS)} policies match")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
