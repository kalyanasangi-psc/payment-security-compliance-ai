#!/usr/bin/env python3
"""Licence gate (increment 1.1).

Reads licences of every installed dependency (npm via license-checker-rseidelsohn, Python via
pip-licenses), normalises them to SPDX identifiers and checks them against
ci-cd/licence-policy.json. For the parser image (--apk) it reads Alpine's package database.
Unknown, restricted and forbidden licences fail unless an approved exception exists.
Usage: licence_gate.py <npm-dir>... --python <service-dir>... --cyclonedx <sbom>... --apk <database>...
"""

from __future__ import annotations

import json
import re
import subprocess  # noqa: S404 - fixed argument lists only, no shell
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
POLICY = json.loads((ROOT / "ci-cd" / "licence-policy.json").read_text())
EXCEPTIONS = json.loads((ROOT / "ci-cd" / "licence-exceptions.json").read_text())["exceptions"]
ALIASES = POLICY["aliases"]


def normalise(raw: str) -> str:
    raw = raw.strip().rstrip("*")
    if raw in ALIASES:
        return str(ALIASES[raw])
    raw = raw.strip("()")
    return str(ALIASES.get(raw, raw))


NOTICE = set(POLICY.get("allowedWithNotice", []))


def verdict(expr: str) -> str:
    """Return allowed / notice / forbidden / restricted / unknown for an SPDX-like expression."""
    expr = expr.strip()
    if not expr or expr.upper() in {"UNKNOWN", "UNLICENSED", "CUSTOM"}:
        return "unknown"
    alternatives = re.split(r"\s+OR\s+|;\s*|\s*/\s*", expr)
    results = []
    for alt in alternatives:
        parts = [normalise(p) for p in re.split(r"\s+AND\s+", alt.strip())]
        if any(p in POLICY["forbidden"] for p in parts):
            results.append("forbidden")
        elif all(p in POLICY["allowed"] for p in parts):
            results.append("allowed")
        elif all(p in POLICY["allowed"] or p in NOTICE for p in parts):
            results.append("notice")
        elif any(p in POLICY["restricted"] for p in parts):
            results.append("restricted")
        else:
            results.append("unknown")
    for level in ("allowed", "notice", "restricted", "unknown", "forbidden"):
        if level in results:
            return level
    return "unknown"


def excepted(name: str, version: str, licence: str) -> bool:
    return any(e["package"] == name and e["version"] in (version, "*") and e["licence"] == licence for e in EXCEPTIONS)


def npm_packages(directory: Path) -> list[tuple[str, str, str]]:
    checker = ROOT / "tools" / "licence-gate" / "node_modules" / ".bin" / "license-checker-rseidelsohn"
    out = subprocess.run(  # noqa: S603
        [str(checker), "--start", str(directory), "--json", "--excludePrivatePackages"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    rows = []
    for key, info in json.loads(out).items():
        name, _, version = key.rpartition("@")
        lic = info.get("licenses", "UNKNOWN")
        rows.append((name, version, " OR ".join(lic) if isinstance(lic, list) else str(lic)))
    return rows


def first_party_python() -> list[str]:
    """Project names of the repository's own Python libraries (libs/*), which services depend on
    by path. They are not third-party: each is linted, tested and licence-gated on its own."""
    names = []
    for pyproject in sorted((ROOT / "libs").glob("*/pyproject.toml")):
        match = re.search(r'^name\s*=\s*"([^"]+)"', pyproject.read_text(), re.MULTILINE)
        if match:
            names.append(match.group(1))
    return names


def python_packages(service: Path) -> list[tuple[str, str, str]]:
    uv = "/opt/homebrew/bin/uv" if Path("/opt/homebrew/bin/uv").exists() else "uv"
    out = subprocess.run(  # noqa: S603
        [
            uv,
            "run",
            "--quiet",
            "--with",
            "pip-licenses==5.5.5",
            "pip-licenses",
            "--format=json",
            "--from=mixed",
            "--ignore-packages",
            "pip-licenses",
            "prettytable",
            "wcwidth",
            service.name,
            *first_party_python(),
        ],
        check=True,
        capture_output=True,
        text=True,
        cwd=service,
    ).stdout
    return [(p["Name"], p["Version"], p["License"]) for p in json.loads(out)]


def gradle_internal(lockfile: Path) -> set[str]:
    """group:name of dependencies that appear only on test or build-tool configurations."""
    internal = set()
    if not lockfile.exists():
        return internal
    for line in lockfile.read_text().splitlines():
        if "=" not in line or line.startswith("#"):
            continue
        gav, configs = line.split("=", 1)
        group_name = ":".join(gav.split(":")[:2])
        conf = {c for c in configs.split(",") if c}
        if conf and not conf & {"compileClasspath", "runtimeClasspath", "productionRuntimeClasspath"}:
            internal.add(group_name)
    return internal


def cyclonedx_packages(sbom: Path) -> list[tuple[str, str, str]]:
    rows = []
    for comp in json.loads(sbom.read_text()).get("components", []):
        # First-party code (group com.psc, e.g. the composite-build pack SDK) is not third-party
        # licensing; npm and Python already exclude own packages the same way.
        if comp.get("group", "") == "com.psc":
            continue
        names = []
        for entry in comp.get("licenses") or []:
            lic = entry.get("license") or {}
            names.append(lic.get("id") or lic.get("name") or entry.get("expression") or "UNKNOWN")
        # Several licences listed in a POM are offered as alternatives.
        expr = " OR ".join(f"({n})" if " " in n else n for n in names) if names else "UNKNOWN"
        rows.append((f"{comp.get('group', '')}:{comp['name']}", comp.get("version", ""), expr))
    return rows


def apk_packages(database: Path) -> list[tuple[str, str, str]]:
    rows = []
    for entry in database.read_text(encoding="utf-8").strip().split("\n\n"):
        fields = dict(line.split(":", 1) for line in entry.splitlines() if line[:2] in ("P:", "V:", "L:"))
        rows.append((f"apk:{fields['P']}", fields["V"], fields.get("L", "UNKNOWN")))
    return rows


def main(argv: list[str]) -> int:
    npm_dirs, py_dirs, sboms, apks, target = [], [], [], [], None
    for arg in argv:
        if arg == "--python":
            target = py_dirs
        elif arg == "--cyclonedx":
            target = sboms
        elif arg == "--apk":
            target = apks
        else:
            (target if target is not None else npm_dirs).append(ROOT / arg)
    failures, warnings, notices, total = [], [], [], 0
    internal = tuple(POLICY.get("internalToolingPrefixes", []))
    for kind, dirs, reader in (("npm", npm_dirs, npm_packages), ("python", py_dirs, python_packages)):
        for d in dirs:
            rel = d.relative_to(ROOT).as_posix() + "/"
            for name, version, lic in reader(d):
                total += 1
                v = verdict(lic)
                if v == "allowed" or excepted(name, version, lic):
                    continue
                line = f"{v.upper():10} {kind}:{rel}: {name}@{version} — {lic}"
                if v == "notice":
                    notices.append(line)
                    continue
                (warnings if v == "restricted" and rel.startswith(internal) else failures).append(line)
    for sbom in sboms:
        internal_java = gradle_internal(sbom.parents[3] / "gradle.lockfile")
        for name, version, lic in cyclonedx_packages(sbom):
            total += 1
            v = verdict(lic)
            if v == "allowed" or excepted(name, version, lic):
                continue
            scope = "build/test" if name in internal_java else "runtime"
            line = f"{v.upper():10} java:{scope}: {name}@{version} — {lic}"
            if v == "notice":
                notices.append(line)
            elif v == "restricted" and name in internal_java:
                warnings.append(line)
            else:
                failures.append(line)
    for database in apks:
        for name, version, lic in apk_packages(database):
            total += 1
            v = verdict(lic)
            if v != "allowed" and not excepted(name, version, lic):
                (notices if v == "notice" else failures).append(f"{v.upper():10} {name}@{version} — {lic}")
    print(f"Licence gate: {total} packages checked, {len(failures)} not allowed, {len(warnings)} internal-tooling warnings")
    for f in sorted(failures):
        print("  " + f)
    for w in sorted(warnings):
        print("  " + w + "  [internal tooling]")
    for n in sorted(notices):
        print("  " + n)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
