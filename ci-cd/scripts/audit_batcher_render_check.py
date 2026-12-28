#!/usr/bin/env python3
"""Checks what modules/audit-batcher makes of the reviewed policies (ADR-0017 amendment 6).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access, and
fails unless both equal their reviewed template, filled by this script. Standard library only.
Usage, from the module: audit_batcher_render_check.py tofu console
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
import parser_policy_lint as reviewed  # noqa: E402

ACCOUNT = "1" * 12
# Two of each, so that a weaker variant for one of them is seen.
CASES = (("dev", "eu-central-1", "db-ABCDEFGHIJKL01234"), ("prod", "eu-west-1", "db-ZYXWVUTSRQPO98765"))
FILES = {"trust": "audit-batcher-trust.json", "permissions": "audit-batcher.json"}


def values(environment: str, region: str, database: str) -> dict[str, str]:
    """What the placeholders of the policies stand for."""
    return {
        "anchor_bucket": f"psc-cell-1-{environment}-audit-anchors-eu-north-1-a1b2c3d4",
        "core_account_id": ACCOUNT,
        "database_resource_id": database,
        "eks_cluster_arn": f"arn:aws:eks:{region}:{ACCOUNT}:cluster/psc-cell-1-{environment}",
        "region": region,
    }


def problems(rendered: dict[str, Any], filled: dict[str, str], files: dict[str, str] = FILES) -> list[str]:
    found = []
    for kind, name in files.items():
        try:
            expected = kms.load(kms.fill((reviewed.DEFAULT_DIR / "iam" / name).read_text(encoding="utf-8"), filled))
            if kms.load(rendered[kind]) != expected:
                found.append(f"{kind}: differs from the reviewed template")
        except (kms.LintError, ValueError, KeyError) as error:
            found.append(f"{kind}: {error}")
    return found


def render(command: list[str], environment: str, region: str, database: str) -> dict[str, Any]:
    filled = values(environment, region, database)
    variables = {
        "cell": "cell-1",
        "environment": environment,
        "geography": "eu",
        "region": region,
        "account_id": ACCOUNT,
        "eks_cluster_arn": filled["eks_cluster_arn"],
        "database_resource_id": database,
        "anchor_bucket": filled["anchor_bucket"],
    }
    return console(command, variables)


def console(command: list[str], variables: dict[str, str]) -> dict[str, Any]:
    """The two policies of a module that names them local.trust and local.permissions."""
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in variables.items())],
            input="jsonencode({ trust = local.trust, permissions = local.permissions })\n",
            capture_output=True,
            text=True,
            timeout=120,
            check=True,
        )
    # The console prints a quoted string holding the JSON.
    rendered: dict[str, Any] = json.loads(json.loads(result.stdout.strip().splitlines()[-1]))
    return rendered


def main(argv: list[str]) -> int:
    try:
        errors = [f"{case[0]}: {problem}" for case in CASES for problem in problems(render(argv[1:], *case), values(*case))]
    except (subprocess.SubprocessError, OSError, ValueError, IndexError) as error:
        print(f"audit batcher render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    for error in errors:
        print(f"audit batcher render: {error}")
    if not errors:
        print("audit batcher render: both policies match the reviewed ones, in two environments")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
