#!/usr/bin/env python3
"""Checks the SCP of the CI account as modules/org-guardrails renders it, not only the template.

Renders it with the module's own code, through `tofu console` with synthetic values and no AWS access, in every
environment, and fails unless it equals the reviewed template with its placeholders filled by this script. The
deploy pipeline must still check the real values (infrastructure/README.md §4).
Standard library only. Usage, from the module: scp_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import scp_policy_lint as scp  # noqa: E402

MANAGEMENT = "5" * 12
CI = "3" * 12
REGIONS = ["eu-central-1", "eu-west-1"]
ENVIRONMENTS = ("dev", "staging", "prod")


def problems(rendered: str) -> list[str]:
    template = (scp.DEFAULT_DIR / scp.FILE).read_text(encoding="utf-8")
    expected = kms.fill(template, {"ci_account_id": CI}).replace('"${registry_regions}"', json.dumps(REGIONS)[1:-1])
    if "${" in rendered:
        return ["placeholder left in the policy"]
    if len(rendered) > scp.MAX_LENGTH:
        return [f"{len(rendered)} characters, more than AWS's limit of {scp.MAX_LENGTH}"]
    try:
        if kms.load(rendered) != kms.load(expected):
            return ["differs from the reviewed template"]
    except (kms.LintError, ValueError) as error:
        return [str(error)]
    return []


def render(command: list[str], environment: str) -> str:
    variables = {
        "environment": environment,
        "management_account_id": MANAGEMENT,
        "ci_account_id": CI,
        "registry_regions": json.dumps(REGIONS),
    }
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in variables.items())],
            input="local.policy\n",
            capture_output=True,
            text=True,
            timeout=120,
            check=True,
        )
    # The console prints a quoted string holding the JSON.
    policy: str = json.loads(result.stdout.strip().splitlines()[-1])
    return policy


def main(argv: list[str]) -> int:
    errors = []
    for environment in ENVIRONMENTS:
        try:
            errors += [f"{environment}: {problem}" for problem in problems(render(argv[1:], environment))]
        except (subprocess.SubprocessError, OSError, ValueError, IndexError) as error:
            print(f"scp render: {type(error).__name__}", file=sys.stderr)
            print(getattr(error, "stderr", "") or "", file=sys.stderr)
            return 2
    for error in errors:
        print(f"scp render: {error}")
    if not errors:
        print("scp render: the SCP of the CI account matches the reviewed template")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
