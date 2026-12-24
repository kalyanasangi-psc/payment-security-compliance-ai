#!/usr/bin/env python3
"""Checks the KMS key policies as modules/kms renders them, not only the templates (1.7 I1).

kms_policy_lint.py checks the templates in infrastructure/policies/kms. This script renders them with
the module's own code, through `tofu console` with synthetic values and no AWS access, and fails unless
for every account:

- the module renders exactly the service and signing keys the manifest places in that account;
- no placeholder is left, and putting the placeholders back gives the reviewed template, unchanged;
- the result passes the same key rules as the template (kms_policy_lint.check_key).

The manifest's admin principal decides the account; this script works that out in its own code, from the
same field. It checks what the module renders with synthetic values. That each key resource gets its own
policy is asserted in the module's tests, and the deploy pipeline must still check the real values
(infrastructure/README.md §4). An escaped IAM variable would be reported as a placeholder; none is used.
Standard library only. Usage, from the module: kms_render_check.py tofu console
"""

from __future__ import annotations

import json
import subprocess  # noqa: S404 - runs the pinned tofu binary given by iac-check.sh
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

import kms_policy_lint as kms  # noqa: E402

ACCOUNTS = {"core": "1" * 12, "testing": "2" * 12, "ci": "3" * 12, "pack_signing": "4" * 12}
SHARED = {"ci", "pack_signing"}  # their keys serve every cell (D-23)
REGION = "eu-central-1"
VALUES = {f"{name}_account_id": value for name, value in ACCOUNTS.items()} | {"region": REGION}


def expected(manifest: dict[str, Any], account: str) -> dict[str, dict[str, Any]]:
    """The manifest entries whose key admin lives in the account, tenant keys excluded."""
    admin = f"arn:aws:iam::${{{account}_account_id}}:role/{kms.KEY_ADMIN_ROLE}"
    return {
        spec["name"]: spec
        for spec in manifest["keys"]
        if spec["class"] != "tenant" and any(grant["principal"] == admin for grant in spec["grants"])
    }


def problems(rendered: dict[str, str], manifest: dict[str, Any], account: str) -> list[str]:
    wanted = expected(manifest, account)
    found = [f"{account}: missing key {name}" for name in sorted(wanted.keys() - rendered.keys())]
    found += [f"{account}: unexpected key {name}" for name in sorted(rendered.keys() - wanted.keys())]
    for name in sorted(wanted.keys() & rendered.keys()):
        spec, text = wanted[name], rendered[name]
        if "${" in text:
            found.append(f"{account}: {name}: placeholder left in the policy")
        for variable, value in VALUES.items():
            text = text.replace(value, f"${{{variable}}}")
        template = (kms.DEFAULT_DIR / spec["file"]).read_text(encoding="utf-8")
        policy = kms.load(text)
        if policy != kms.load(kms.fill(template, spec.get("vars", {}))):
            found.append(f"{account}: {name}: differs from the reviewed template")
        found += [f"{account}: {name}: {error}" for error in kms.check_key(spec, policy)]
    return found


def render(command: list[str], account: str) -> dict[str, str]:
    variables = {
        "cell": "shared" if account in SHARED else "cell-1",
        "environment": "dev",
        "geography": "eu",
        "region": REGION,
        "account": account,
        "account_ids": json.dumps(ACCOUNTS),
    }
    arguments = [f"-var={name}={value}" for name, value in variables.items()]
    # Each run gets an empty state of its own, so runs side by side do not wait for one lock.
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *arguments],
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
    manifest = kms.load((kms.DEFAULT_DIR / "manifest.json").read_text(encoding="utf-8"))
    errors: list[str] = []
    count = 0
    with ThreadPoolExecutor(max_workers=len(ACCOUNTS)) as pool:
        runs = {account: pool.submit(render, argv[1:], account) for account in ACCOUNTS}
    for account, run in runs.items():
        try:
            rendered = run.result()
        except (subprocess.SubprocessError, OSError, ValueError, IndexError) as error:
            print(f"kms render: {account}: {type(error).__name__}", file=sys.stderr)
            print(getattr(error, "stderr", "") or "", file=sys.stderr)
            return 2
        count += len(rendered)
        try:
            errors += problems(rendered, manifest, account)
        except kms.LintError as error:
            errors.append(f"{account}: {error}")
    total = sum(spec["class"] != "tenant" for spec in manifest["keys"])
    if count != total:
        errors.append(f"{count} keys rendered, but the manifest has {total} non-tenant keys")
    for error in errors:
        print(f"kms render: {error}")
    if not errors:
        print(f"kms render: {count} policies in {len(ACCOUNTS)} accounts match the reviewed templates")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
