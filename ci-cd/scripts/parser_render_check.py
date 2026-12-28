#!/usr/bin/env python3
"""Checks what modules/parser makes of the reviewed policies, and its container (ADR-0010 amendment 13).

Renders them with the module's own code, through `tofu console` with synthetic values and no AWS access,
and fails unless each policy equals its reviewed template, filled by this script, and the container is
exactly the isolated one below. The parsers' VPC id exists after an apply only; the module's tests check
where it goes. The deploy pipeline must still check the real values (infrastructure/README.md §4).
Standard library only. Usage, from the module: parser_render_check.py tofu console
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
import parser_policy_lint as parser  # noqa: E402

ACCOUNT, REGISTRY = "1" * 12, "2" * 12
# Two of each, so that a weaker variant for one of them is seen.
CASES = (("dev", "eu-central-1"), ("prod", "eu-west-1"))


def values(environment: str, region: str) -> dict[str, str]:
    """What the placeholders of the policies stand for."""
    cell = f"psc-cell-1-{environment}"
    return {
        "core_account_id": ACCOUNT,
        "eks_cluster_arn": f"arn:aws:eks:{region}:{ACCOUNT}:cluster/{cell}",
        "intermediate_bucket": f"{cell}-intermediate-{region}-a1b2c3d4",
        "name": f"{cell}-parser",
        "parser_vpc_id": "@parser_vpc_id@",
        "quarantine_bucket": f"{cell}-quarantine-{region}-a1b2c3d4",
        "region": region,
        "registry_account_id": REGISTRY,
    }


def image(region: str) -> str:
    return f"{REGISTRY}.dkr.ecr.{region}.amazonaws.com/psc-parser@sha256:{'0' * 64}"


# AWS quotas: all inline policies of a role, a trust policy, an endpoint policy; characters.
LIMITS = {"permissions": 10240, "trust": 2048, "endpoints": 20480}


def container(filled: dict[str, str]) -> dict[str, Any]:
    """Everything about the container. A new member, such as a log configuration, fails."""
    return {
        "name": "parser",
        "image": image(filled["region"]),
        "essential": True,
        "cpu": 1024,
        "memory": 8192,
        "entryPoint": ["python", "-I", "-m", "psc_evidence.pipeline.parser_task"],
        "command": [],
        "user": "10001:10001",
        "privileged": False,
        "readonlyRootFilesystem": True,
        "linuxParameters": {"capabilities": {"drop": ["ALL"]}, "initProcessEnabled": False},
        "ulimits": [{"name": "nofile", "softLimit": 1024, "hardLimit": 1024}],
        "mountPoints": [{"sourceVolume": "work", "containerPath": "/work", "readOnly": False}],
        "environment": [
            {"name": "PSC_AWS_REGION", "value": filled["region"]},
            {"name": "PSC_INTERMEDIATE_BUCKET", "value": filled["intermediate_bucket"]},
            {"name": "PSC_QUARANTINE_BUCKET", "value": filled["quarantine_bucket"]},
            {"name": "TMPDIR", "value": "/work"},
        ],
    }


def templates() -> dict[str, dict[str, Path]]:
    """Which file each rendered policy must come from."""
    roles = {spec["name"]: spec for spec in parser.MANIFESTS["iam"]["roles"] if spec["name"].startswith("psc-parser-")}
    iam, endpoints = (parser.DEFAULT_DIR / kind for kind in ("iam", "endpoints"))
    return {
        "trust": {name: iam / spec["trust"] for name, spec in roles.items()},
        "permissions": {name: iam / spec["permissions"] for name, spec in roles.items()},
        "endpoints": {spec["service"]: endpoints / spec["file"] for spec in parser.MANIFESTS["endpoints"]["endpoints"]},
    }


def problems(rendered: dict[str, Any], filled: dict[str, str]) -> list[str]:
    found = [] if rendered["container"] == container(filled) else ["the container differs from the reviewed one"]
    for kind, files in templates().items():
        if set(rendered[kind]) != set(files):
            found.append(f"{kind}: rendered for {sorted(rendered[kind])}, expected {sorted(files)}")
            continue
        for name, path in files.items():
            text = rendered[kind][name]
            if "${" in text:
                found.append(f"{kind} {name}: placeholder left in the policy")
            try:
                policy = kms.load(text)
                if policy != kms.load(kms.fill(path.read_text(encoding="utf-8"), filled)):
                    found.append(f"{kind} {name}: differs from the reviewed template")
                if len(json.dumps(policy, separators=(",", ":"))) > LIMITS[kind]:
                    found.append(f"{kind} {name}: longer than AWS allows")
            except (kms.LintError, ValueError) as error:
                found.append(f"{kind} {name}: {error}")
    return found


def render(command: list[str], environment: str, region: str) -> dict[str, Any]:
    filled = values(environment, region)
    variables = {
        "cell": "cell-1",
        "environment": environment,
        "geography": "eu",
        "region": region,
        "account_id": ACCOUNT,
        "availability_zone_ids": '{ a = "tst1-az1", b = "tst1-az2", c = "tst1-az3" }',
        "vpc_cidr": "10.99.0.0/24",
        "quarantine_bucket": filled["quarantine_bucket"],
        "intermediate_bucket": filled["intermediate_bucket"],
        "image": image(region),
        "eks_cluster_arn": filled["eks_cluster_arn"],
    }
    wanted = (
        "jsonencode({ container = local.container, trust = local.trust_policies, "
        "permissions = local.permissions, endpoints = local.endpoint_policies })\n"
    )
    with tempfile.TemporaryDirectory() as empty:
        result = subprocess.run(  # noqa: S603 - fixed arguments, no shell
            [*command, f"-state={empty}/none.tfstate", *(f"-var={name}={value}" for name, value in variables.items())],
            input=wanted,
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
        print(f"parser render: {type(error).__name__}", file=sys.stderr)
        print(getattr(error, "stderr", "") or "", file=sys.stderr)
        return 2
    for error in errors:
        print(f"parser render: {error}")
    if not errors:
        print("parser render: 7 policies and the container match the reviewed ones, in two environments")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
