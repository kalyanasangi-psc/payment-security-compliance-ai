#!/usr/bin/env python3
"""Checks the bucket policies as modules/s3-evidence renders them, not only the templates (1.7 I1).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access,
and fails unless each one equals the reviewed template with its placeholders filled by this script. That
each bucket gets its own policy is asserted in the module's tests. The deploy pipeline must still check the
real values (infrastructure/README.md §4). Standard library only.
Usage, from the module: s3_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402
import s3_policy_lint as s3  # noqa: E402

ACCOUNT, REGION, SUFFIX = "1" * 12, "eu-central-1", "a1b2c3d4"
KEY = f"arn:aws:kms:{REGION}:{ACCOUNT}:key/00000000-0000-4000-8000-00000000000a"
ENDPOINTS = ["vpce-0123456789abcdef0", "vpce-0aaaaaaaaaaaaaaaa"]
PARSER_ENDPOINT = "vpce-0cccccccccccccccc"


def endpoints(bucket: str) -> list[str]:
    """The parser tasks reach the two buckets of the pipeline, never the evidence."""
    return ENDPOINTS if bucket == "evidence" else sorted([*ENDPOINTS, PARSER_ENDPOINT])


def problems(rendered: dict[str, str]) -> list[str]:
    found = []
    if set(rendered) != set(s3.BUCKETS):
        found.append(f"policies rendered for {sorted(rendered)}, expected {sorted(s3.BUCKETS)}")
    manifest = kms.load((s3.DEFAULT_DIR / "manifest.json").read_text(encoding="utf-8"))
    for spec in manifest["buckets"]:
        name = spec["name"]
        if name not in rendered:
            continue
        template = (s3.DEFAULT_DIR / spec["file"]).read_text(encoding="utf-8")
        values = {
            "bucket": f"psc-cell-1-dev-{name}-{REGION}-{SUFFIX}",
            "core_account_id": ACCOUNT,
            "region": REGION,
            "quarantine_key_arn": KEY,
        }
        expected = kms.fill(template, values).replace('"${s3_endpoint_ids}"', json.dumps(endpoints(name))[1:-1])
        if "${" in rendered[name]:
            found.append(f"{name}: placeholder left in the policy")
        try:
            if kms.load(rendered[name]) != kms.load(expected):
                found.append(f"{name}: differs from the reviewed template")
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
        "name_suffix": SUFFIX,
        "quarantine_key_arn": KEY,
        "s3_endpoint_ids": json.dumps(ENDPOINTS),
        "parser_s3_endpoint_id": PARSER_ENDPOINT,
        "portal_origins": '["https://portal.example.com"]',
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
        print(f"s3 render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    errors = problems(rendered)
    for error in errors:
        print(f"s3 render: {error}")
    if not errors:
        print(f"s3 render: {len(rendered)} bucket policies match the reviewed templates")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
