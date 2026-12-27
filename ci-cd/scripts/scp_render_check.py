#!/usr/bin/env python3
"""Checks the organisation rules as modules/org-guardrails renders them, not only the templates.

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access, in every
environment, and fails unless each equals the reviewed template with its placeholders filled by this script. The
tenant-key guard is one of them, once for each core account. The deploy pipeline must still check the real values
(infrastructure/README.md §4).
Standard library only. Usage, from the module: scp_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import scp_policy_lint as scp  # noqa: E402

MANAGEMENT = "5" * 12
CI = "3" * 12
LOG_ARCHIVE = "4" * 12
# Two core accounts with different DR regions, so that a mix-up shows.
CORE = {"1" * 12: "eu-west-1", "2" * 12: "us-west-2"}
OTHER = "6" * 12
SECURITY = "7" * 12
UNIT = "ou-abcd-12345678"
REGIONS = ["eu-central-1", "eu-west-1"]
ENVIRONMENTS = ("dev", "staging", "prod")


def expected() -> dict[str, Any]:
    texts = {name: (scp.DEFAULT_DIR / f"{name}.json").read_text(encoding="utf-8") for name in scp.POLICIES}
    texts["ci-account"] = kms.fill(texts["ci-account"], {"ci_account_id": CI}).replace(
        '"${registry_regions}"', json.dumps(REGIONS)[1:-1]
    )
    texts["platform"] = kms.fill(texts["platform"], {"security_account_id": SECURITY})
    guard = (kms.DEFAULT_DIR / "scp-tenant-key-guard.json").read_text(encoding="utf-8")
    for account, region in CORE.items():
        texts[f"tenant-keys-{account}"] = kms.fill(guard, {"core_account_id": account, "dr_region": region})
    # $${ is how a template writes a variable of AWS.
    return {name: kms.load(text.replace("$${", "${")) for name, text in texts.items()}


def problems(rendered: dict[str, str]) -> list[str]:
    wanted = expected()
    if set(rendered) != set(wanted):
        return [f"policies rendered: {sorted(rendered)}, expected {sorted(wanted)}"]
    found = []
    for name, text in sorted(rendered.items()):
        if "${" in text.replace(scp.CALLERS_ACCOUNT[1:], ""):
            found.append(f"{name}: placeholder left in the policy")
        elif len(text) > scp.MAX_LENGTH:
            found.append(f"{name}: {len(text)} characters, more than AWS's limit of {scp.MAX_LENGTH}")
        else:
            try:
                if kms.load(text) != wanted[name]:
                    found.append(f"{name}: differs from the reviewed template")
            except (kms.LintError, ValueError) as error:
                found.append(f"{name}: {error}")
    return found


def render(command: list[str], environment: str) -> dict[str, str]:
    variables = {
        "environment": environment,
        "management_account_id": MANAGEMENT,
        "platform_unit_id": UNIT,
        "ci_account_id": CI,
        "log_archive_account_id": LOG_ARCHIVE,
        "security_account_id": SECURITY,
        "other_accounts": json.dumps([OTHER]),
        "core_accounts": json.dumps(CORE),
        "registry_regions": json.dumps(REGIONS),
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
        print(f"scp render: {len(expected())} organisation rules match the reviewed templates")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
