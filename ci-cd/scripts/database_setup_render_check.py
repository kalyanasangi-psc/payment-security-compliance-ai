#!/usr/bin/env python3
"""Checks what modules/database-setup makes of the reviewed policies (ADR-0024 rev 6), as
audit_batcher_render_check.py does for the batcher. Standard library only.
Usage, from the module: database_setup_render_check.py tofu console
"""

from __future__ import annotations

import subprocess  # noqa: S404 - only for the type of its errors
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import audit_batcher_render_check as batcher  # noqa: E402

FILES = {"trust": "database-setup-trust.json", "permissions": "database-setup.json"}
SECRET = "rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123"  # noqa: S105 - a name, not a secret
CASES = (("dev", "eu-central-1"), ("prod", "eu-west-1"))


def variables(environment: str, region: str) -> dict[str, str]:
    return {
        "cell": "cell-1",
        "environment": environment,
        "geography": "eu",
        "region": region,
        "account_id": batcher.ACCOUNT,
        "eks_cluster_arn": f"arn:aws:eks:{region}:{batcher.ACCOUNT}:cluster/psc-cell-1-{environment}",
        "master_secret_arn": f"arn:aws:secretsmanager:{region}:{batcher.ACCOUNT}:secret:{SECRET}",
    }


def main(argv: list[str]) -> int:
    errors = []
    try:
        for case in CASES:
            given = variables(*case)
            errors += [f"{case[0]}: {p}" for p in batcher.problems(batcher.console(argv[1:], given), given, FILES)]
    except (subprocess.SubprocessError, OSError, ValueError, IndexError) as error:
        print(f"database setup render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    for error in errors:
        print(f"database setup render: {error}")
    if not errors:
        print("database setup render: both policies match the reviewed ones, in two environments")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
