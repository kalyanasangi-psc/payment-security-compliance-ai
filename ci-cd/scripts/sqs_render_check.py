#!/usr/bin/env python3
"""Checks the queue policies as modules/sqs renders them, not only the templates (1.7 I1).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access,
and fails unless each one equals the reviewed template with its placeholders filled by this script and
fits AWS's quotas. That each queue gets its own policy is asserted in the module's tests. The deploy
pipeline must still check the real values (infrastructure/README.md §4). Standard library only.
Usage, from the module: sqs_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import sqs_policy_lint as sqs  # noqa: E402

ACCOUNT, REGION = "1" * 12, "eu-central-1"
BUCKET = f"psc-cell-1-dev-quarantine-{REGION}-a1b2c3d4"
ENDPOINTS = ["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa"]


def problems(rendered: dict[str, str]) -> list[str]:
    found = []
    if set(rendered) != set(sqs.QUEUES):
        found.append(f"policies rendered for {sorted(rendered)}, expected {sorted(sqs.QUEUES)}")
    manifest = kms.load((sqs.DEFAULT_DIR / "manifest.json").read_text(encoding="utf-8"))
    for spec in manifest["queues"]:
        name = spec["name"]
        if name not in rendered:
            continue
        template = (sqs.DEFAULT_DIR / spec["file"]).read_text(encoding="utf-8")
        values = {
            "core_account_id": ACCOUNT,
            "quarantine_bucket": BUCKET,
            "queue": f"psc-cell-1-dev-ingest-{name}",
            "region": REGION,
        }
        expected = kms.fill(template, values).replace('"${sqs_endpoint_ids}"', json.dumps(ENDPOINTS)[1:-1])
        if "${" in rendered[name]:
            found.append(f"{name}: placeholder left in the policy")
        try:
            policy = kms.load(rendered[name])
            if policy != kms.load(expected):
                found.append(f"{name}: differs from the reviewed template")
            found += [f"{name}: {problem}" for problem in sqs.quota_problems(policy)]
        except (kms.LintError, ValueError) as error:
            found.append(f"{name}: {error}")
    return found


def render(command: list[str]) -> dict[str, str]:
    variables = {
        "cell": "cell-1",
        "environment": "dev",
        "geography": "eu",
        "region": REGION,
        "account_id": ACCOUNT,
        "quarantine_bucket": BUCKET,
        "sqs_endpoint_ids": json.dumps(ENDPOINTS),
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
    try:
        rendered = render(argv[1:])
    except (subprocess.SubprocessError, OSError, ValueError, IndexError) as error:
        print(f"sqs render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    errors = problems(rendered)
    for error in errors:
        print(f"sqs render: {error}")
    if not errors:
        print(f"sqs render: {len(rendered)} queue policies match the reviewed templates")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
