#!/usr/bin/env python3
"""Checks the repository policies as modules/registry renders them, not only the templates.

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access, for
the home region and for a copy, in every environment, and fails unless each one equals the reviewed template with its placeholders
filled by this script. The deploy pipeline must still check the real values (infrastructure/README.md §4).
Standard library only. Usage, from the module: ecr_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import ecr_policy_lint as ecr  # noqa: E402
import kms_policy_lint as kms  # noqa: E402

CI = "3" * 12
CORE = ["1" * 12, "2" * 12]
REGIONS = {"home": "eu-central-1", "copy": "eu-west-1"}
# The registry serves them all, so none may have a policy of its own.
ENVIRONMENTS = ("dev", "staging", "prod")


def problems(kind: str, rendered: dict[str, str]) -> list[str]:
    found = []
    if set(rendered) != set(ecr.PULLERS):
        found.append(f"{kind}: policies rendered for {sorted(rendered)}, expected {sorted(ecr.PULLERS)}")
    template = (ecr.DEFAULT_DIR / ecr.KINDS[kind]).read_text(encoding="utf-8")
    for name, role in ecr.PULLERS.items():
        if name not in rendered:
            continue
        expected = kms.fill(template, {"ci_account_id": CI})
        for placeholder, arns in (
            ("core_account_roots", [f"arn:aws:iam::{account}:root" for account in CORE]),
            ("puller_role_arns", [f"arn:aws:iam::{account}:role/{role}" for account in CORE]),
        ):
            expected = expected.replace(f'"${{{placeholder}}}"', json.dumps(arns)[1:-1])
        if "${" in rendered[name]:
            found.append(f"{kind} {name}: placeholder left in the policy")
        try:
            if kms.load(rendered[name]) != kms.load(expected):
                found.append(f"{kind} {name}: differs from the reviewed template")
        except (kms.LintError, ValueError) as error:
            found.append(f"{kind} {name}: {error}")
    return found


def render(command: list[str], region: str, environment: str) -> dict[str, str]:
    variables = {
        "environment": environment,
        "region": region,
        "home_region": REGIONS["home"],
        "copy_regions": json.dumps([REGIONS["copy"]]),
        "account_id": CI,
        "core_account_ids": json.dumps(CORE),
    }
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in variables.items())],
            input="jsonencode(local.policies)\n",
            capture_output=True,
            text=True,
            timeout=120,
            check=True,
        )
    # The console prints a quoted string holding the JSON.
    policies: dict[str, str] = json.loads(json.loads(result.stdout.strip().splitlines()[-1]))
    return policies


def main(argv: list[str]) -> int:
    errors = []
    for kind, environment in ((k, e) for k in REGIONS for e in ENVIRONMENTS):
        try:
            errors += problems(kind, render(argv[1:], REGIONS[kind], environment))
        except (subprocess.SubprocessError, OSError, ValueError, IndexError) as error:
            print(f"ecr render: {type(error).__name__}", file=sys.stderr)
            print(getattr(error, "stderr", "") or "", file=sys.stderr)
            return 2
    for error in errors:
        print(f"ecr render: {error}")
    if not errors:
        print("ecr render: the policies of the home region and of a copy match the reviewed templates")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
