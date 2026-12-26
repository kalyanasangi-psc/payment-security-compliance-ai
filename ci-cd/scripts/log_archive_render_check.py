#!/usr/bin/env python3
"""Checks the bucket policies as modules/audit-anchors and modules/trail-archive render them (ADR-0017 amendment 4).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access, in
every environment and for several epochs, and fails unless each equals the reviewed template with its
placeholders filled by this script. The deploy pipeline must still check the real values
(infrastructure/README.md §4). Standard library only.
Usage, from the module: log_archive_render_check.py anchors|trail tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import log_archive_policy_lint as archive  # noqa: E402

CORE, ARCHIVE, MANAGEMENT = "1" * 12, "4" * 12, "5" * 12
REGION, SUFFIX, ORGANIZATION = "eu-north-1", "a1b2c3d4", "o-a1b2c3d4e5"
COMMON = {
    "geography": "eu",
    "region": REGION,
    "cell_regions": '["eu-central-1", "eu-west-1"]',
    "log_archive_account_id": ARCHIVE,
    "name_suffix": SUFFIX,
}
INPUTS = {
    "anchors": {"cell": "cell-1", "core_account_id": CORE},
    "trail": {
        "management_account_id": MANAGEMENT,
        "organization_id": ORGANIZATION,
        "trail_name": "psc-organisation",
        "trail_region": "eu-central-1",
    },
}
CASES = {
    "anchors": [
        *({"environment": environment, "current_epoch": "0"} for environment in ("dev", "staging", "prod")),
        *({"environment": "prod", "current_epoch": epoch} for epoch in ("none", "1", "9999")),
    ],
    "trail": [{"environment": "dev"}, {"environment": "prod"}],
}


def writable(epoch: str) -> list[str]:
    """What may be written in this epoch, besides the records of a restore."""
    if epoch == "none":
        return []
    if epoch == "0":
        return archive.ANCHOR_KEYS["first"]
    return [key.replace("${epoch}", f"e{int(epoch):04d}") for key in archive.ANCHOR_KEYS["later"]]


def expected(name: str, case: dict[str, str]) -> str:
    if name == "anchors":
        bucket = f"psc-cell-1-{case['environment']}-audit-anchors-{REGION}-{SUFFIX}"
        values = {"core_account_id": CORE}
        objects = [f"arn:aws:s3:::{bucket}/{key}" for key in [*writable(case["current_epoch"]), "restores/*"]]
    else:
        bucket, objects = f"psc-{case['environment']}-trail-{REGION}-{SUFFIX}", []
        values = {
            "management_account_id": MANAGEMENT,
            "organization_id": ORGANIZATION,
            "trail_arn": f"arn:aws:cloudtrail:eu-central-1:{MANAGEMENT}:trail/psc-organisation",
        }
    template = (archive.DEFAULT_DIR / f"{name}-bucket.json").read_text(encoding="utf-8")
    text = kms.fill(template, values | {"bucket": bucket, "log_archive_account_id": ARCHIVE})
    return text.replace('"${writable_objects}"', json.dumps(objects)[1:-1])


def problems(name: str, case: dict[str, str], rendered: str) -> list[str]:
    if "${" in rendered:
        return [f"{case}: placeholder left in the policy"]
    try:
        if kms.load(rendered) != kms.load(expected(name, case)):
            return [f"{case}: differs from the reviewed template"]
    except (kms.LintError, ValueError) as error:
        return [f"{case}: {error}"]
    return []


def render(command: list[str], variables: dict[str, str]) -> str:
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in variables.items())],
            input="jsonencode(local.policy)\n",
            capture_output=True,
            text=True,
            timeout=120,
            check=True,
        )
    # The console prints a quoted string holding a JSON string holding the policy.
    policy: str = json.loads(json.loads(result.stdout.strip().splitlines()[-1]))
    return policy


def main(argv: list[str]) -> int:
    try:
        name = argv[1]
        cases = CASES[name]
        errors = [e for case in cases for e in problems(name, case, render(argv[2:], COMMON | INPUTS[name] | case))]
    except (subprocess.SubprocessError, OSError, ValueError, LookupError) as error:
        print(f"log-archive render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    for error in errors:
        print(f"log-archive render: {name}: {error}")
    if not errors:
        print(f"log-archive render: {name}: {len(cases)} cases match the reviewed template")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
