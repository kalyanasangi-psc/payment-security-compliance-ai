#!/usr/bin/env python3
"""Checks what modules/org-trail, guardduty, security-hub and org-detection make of the reviewed files (ADR-0013).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access, and fails
unless each filter equals the one detection_policy_lint.py builds from the reviewed rules, each policy the
reviewed file with its placeholders filled here, and the settings of GuardDuty and Security Hub the reviewed ones. The deploy
pipeline must still check the real values (infrastructure/README.md §4). Standard library only.
Usage, from the module: detection_render_check.py trail|guardduty|checks|organisation tofu console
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

ARCHIVE, MANAGEMENT, SECURITY = "4" * 12, "5" * 12, "7" * 12
REGION, ORGANIZATION, TRAIL = "eu-central-1", "o-a1b2c3d4e5", "psc-organisation"
HUB_REGIONS = [REGION, "eu-north-1", "us-east-1"]
SHARED = {"environment": "prod", "organization_id": ORGANIZATION, "security_account_id": SECURITY}
INPUTS = {
    "trail": SHARED
    | {
        "region": REGION,
        "management_account_id": MANAGEMENT,
        "log_archive_account_id": ARCHIVE,
        "trail_name": TRAIL,
        "bucket_name": "psc-prod-trail-eu-north-1-a1b2c3d4",
        "anchor_buckets": "[]",
        "evidence_buckets": "[]",
    },
    "guardduty": SHARED | {"home_region": REGION},
    "checks": SHARED | {"home_region": REGION, "organization_root_id": "r-ab12", "security_hub_regions": json.dumps(HUB_REGIONS)},
    "organisation": SHARED
    | {"management_account_id": MANAGEMENT, "home_region": REGION, "security_hub_regions": json.dumps(HUB_REGIONS)},
}
VALUES = {
    "home_region": REGION,
    "log_archive_account_id": ARCHIVE,
    "log_group": "psc-organisation-trail",
    "management_account_id": MANAGEMENT,
    "organization_id": ORGANIZATION,
    "regions": '","'.join(HUB_REGIONS),
    "security_account_id": SECURITY,
    "trail_arn": f"arn:aws:cloudtrail:{REGION}:{MANAGEMENT}:trail/{TRAIL}",
    "trail_region": REGION,
}
TOPICS = {
    "topic": f"arn:aws:sns:{REGION}:{MANAGEMENT}:psc-alarms-p1-security",
    "findings-topic": f"arn:aws:sns:{REGION}:{SECURITY}:psc-alarms-p1-findings",
}
# Per module: its local value for each reviewed file.
POLICIES = {
    "trail": {"trail-role-trust": "role_trust", "trail-role-permissions": "role_permissions", "topic": "topic_policy"},
    "guardduty": {
        "findings-topic": "topic_policy",
        "forwarder-role-trust": "forwarder_trust",
        "forwarder-role-permissions": "forwarder_permissions",
    },
    "checks": {},
    "organisation": {"ai-opt-out": "opt_out", "security-hub-plan": "hub_plan"},
}
OTHERS = {
    "trail": "filters = { for n, f in local.filters : n => f.pattern }",
    "guardduty": "pattern = local.pattern, message = local.message, regions = local.regions, protections = local.protections",
    "checks": ", ".join(f"{name} = local.{name}" for name in ("pattern", "message", "standards", "off", "linked")),
    "organisation": "regions = local.regions",
}


def filled(name: str) -> str:
    text = (detection.DEFAULT_DIR / f"{name}.json").read_text(encoding="utf-8")
    values = VALUES | {"topic_arn": TOPICS.get(name, "")}
    return kms.fill(text, {key: values[key] for key in set(kms.PLACEHOLDER.findall(text))})


def finding_pattern(severity: int) -> dict[str, Any]:
    return {
        "source": ["aws.guardduty"],
        "detail-type": ["GuardDuty Finding"],
        "detail": {"severity": [{"numeric": [">=", severity]}]},
    }


def check_pattern(severity: str) -> dict[str, Any]:
    """A failed check of Security Hub itself, not yet handled."""
    wanted = {
        "ProductArn": [{"wildcard": "arn:aws:securityhub:*::product/aws/securityhub"}],
        "Compliance": {"Status": ["FAILED"]},
        "RecordState": ["ACTIVE"],
        "Severity": {"Label": [severity]},
        "Workflow": {"Status": ["NEW"]},
    }
    return {"source": ["aws.securityhub"], "detail-type": ["Security Hub Findings - Imported"], "detail": {"findings": wanted}}


def hub_problems(rendered: dict[str, Any]) -> list[str]:
    config = json.loads((detection.DEFAULT_DIR / "security-hub.json").read_text(encoding="utf-8"))
    wanted = {
        "pattern": check_pattern(config["severity"]),
        "message": config["message"]["text"],
        "standards": [f"arn:aws:securityhub:{REGION}::standards/{name}" for name in config["standards"]],
        "off": sorted(config["switchedOff"]),
        "linked": HUB_REGIONS[1:],
    }
    actual = rendered | {name: json.loads(rendered[name]) for name in ("pattern", "message")}
    return [f"{name}: differs from the reviewed file" for name in wanted if actual[name] != wanted[name]]


def filter_problems(actual: dict[str, str]) -> list[str]:
    wanted = detection.filters(json.loads(filled("alarms"))["alarms"])
    errors = [f"{name}: the filter differs from its rule" for name in sorted(wanted) if actual.get(name) != wanted[name]]
    return errors + [f"{name}: a filter without a rule" for name in sorted(set(actual) - set(wanted))]


def guardduty_problems(rendered: dict[str, Any], config: dict[str, Any]) -> list[str]:
    errors = []
    if json.loads(rendered["pattern"]) != finding_pattern(config["minimumSeverity"]):
        errors.append("pattern: differs from the reviewed severity")
    if json.loads(rendered["message"]) != config["message"]["text"]:
        errors.append("message: differs from the reviewed text")
    wanted = {
        f"{region}/{name}": {
            "region": region,
            "name": name,
            "on": body["on"],
            "parts": body.get("parts", {}),
            "members": not body.get("detectorOnly", False),
        }
        for region in config["regions"]
        for name, body in config["protections"].items()
    }
    if rendered["protections"] != wanted:
        errors.append("protections: differ from the reviewed file")
    return errors


def problems(which: str, rendered: dict[str, Any]) -> list[str]:
    config = json.loads((detection.DEFAULT_DIR / "guardduty.json").read_text(encoding="utf-8"))
    errors = []
    if which == "trail":
        errors += filter_problems(rendered["filters"])
    elif which == "checks":
        errors += hub_problems(rendered)
    elif rendered["regions"] != config["regions"]:
        errors.append("regions: differ from the reviewed file")
    if which == "guardduty":
        errors += guardduty_problems(rendered, config)
    for name in POLICIES[which]:
        if json.loads(rendered[name]) != json.loads(filled(name)):
            errors.append(f"{name}: differs from the reviewed policy")
    return errors


def render(which: str, command: list[str]) -> dict[str, Any]:
    policies = ", ".join(f"{name} = local.{local}" for name, local in POLICIES[which].items())
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in INPUTS[which].items())],
            input=f"jsonencode({{ {', '.join(filter(None, [OTHERS[which], policies]))} }})\n",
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
        rendered = render(argv[1], argv[2:])
        errors = problems(argv[1], rendered)
    except (subprocess.SubprocessError, OSError, ValueError, LookupError, kms.LintError) as error:
        print(f"detection render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    for error in errors:
        print(f"detection render: {error}")
    if not errors:
        print(f"detection render: {argv[1]}: everything matches the reviewed files")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
