#!/usr/bin/env python3
"""Checks the finished parser image without running it (ADR-0010 amendment 14).

It reads the archive of `docker save` and accepts only the locked Alpine packages, pypdf, our listed
modules exactly as they are in this repository, and the few files that assemble.py adds. No shell, nothing
writable but /work. Packages' files are compared with the hashes in Alpine's database, pypdf with its wheel.
packages.sha256 in the repository says what that database must be. User, start command, volume and
environment must be those of the task definition that parser_render_check.py expects of modules/parser, so
that image and module cannot drift apart.
Standard library only. Usage: parser_image_check.py <image.tar> [--architecture amd64] [--apk-database <copy>]
   or: parser_image_check.py <image.tar> --scan-report <Trivy's JSON>
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import io
import json
import re
import sys
import tarfile
import zipfile
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

SERVICE = Path(__file__).resolve().parents[2] / "evidence-collection"
sys.path.insert(0, str(SERVICE / "parser-image"))

import assemble  # noqa: E402
import parser_render_check as module  # noqa: E402

DATABASE = "lib/apk/db/installed"
SITE = "usr/lib/python3.14/site-packages/"
PROGRAMS = {"python", "python3", "python3.14", "tesseract"}
NAME = re.compile(r"[\w.+/ ()@,=-]+", re.ASCII)
# The user, and the name by which the task definition starts Python (a link).
ADDED = {"etc/passwd": b"parser:x:10001:10001::/:/none\n", "etc/group": b"parser:x:10001:\n", "usr/bin/python": b"python3"}
APK_NAMES = {"amd64": "x86_64", "arm64": "aarch64"}
# Members of the image's settings that say nothing about what it does.
HARMLESS = {"ArgsEscaped", "Domainname", "Hostname", "Image"}


def read_lines(path: Path) -> list[str]:
    return [x for x in path.read_text(encoding="utf-8").splitlines() if x and not x.startswith("#")]


def packages(database: str) -> tuple[dict[str, str], dict[str, str], list[str]]:
    """The packages with their versions, every file of theirs with its hash, and what is wrong."""
    versions: dict[str, str] = {}
    files: dict[str, str] = {}
    found = []
    for entry in database.strip().split("\n\n"):
        members = [line.partition(":")[::2] for line in entry.splitlines()]
        names, numbers = ([v for k, v in members if k == key] for key in "PV")
        if len(names) != 1 or len(numbers) != 1 or names[0] in versions:
            found.append(f"package database: an entry with names {names} and versions {numbers}")
            continue
        versions[names[0]] = numbers[0]
        folder = last = ""
        for key, value in members:
            if key == "F":
                folder = value
            elif key == "R":
                last = f"{folder}/{value}"
                if last in files:
                    found.append(f"{last} belongs to two packages")
                files[last] = ""
            elif key == "Z" and last:
                files[last] = value
    return versions, files, found


def digest(data: bytes) -> str:
    """As in Alpine's database; of a symbolic link it is the hash of its target."""
    return "Q1" + base64.b64encode(hashlib.sha1(data, usedforsecurity=False).digest()).decode()


def config_problems(config: dict[str, Any], architecture: str | None) -> list[str]:
    task = module.container(module.values("dev", "eu-central-1"))
    [mount] = task["mountPoints"]
    [folder] = [e["value"] for e in task["environment"] if e["name"] == "TMPDIR"]
    expected = {
        "User": task["user"],
        "Entrypoint": task["entryPoint"],
        "Env": ["PATH=/usr/bin", f"TMPDIR={folder}"],
        "Volumes": {mount["containerPath"]: {}},
    }
    settings = {k: v for k, v in config.get("config", {}).items() if v and k not in HARMLESS}
    if settings.get("WorkingDir") == "/":
        del settings["WorkingDir"]
    found = [
        f"{name} is {settings.get(name)!r}, expected {expected.get(name)!r}"
        for name in sorted(settings.keys() | expected.keys())
        if settings.get(name) != expected.get(name)
    ]
    if architecture and config.get("architecture") != architecture:
        found.append(f"built for {config.get('architecture')}, expected {architecture}")
    return found


def entry_problem(entry: tarfile.TarInfo) -> str | None:
    name = entry.name.removeprefix("./").rstrip("/")
    if not (entry.isfile() or entry.isdir() or entry.issym()):
        return "is neither a file, a folder nor a symbolic link"
    if any("xattr" in key.lower() for key in entry.pax_headers):
        return "has extended attributes"
    if name == "work":
        good = entry.isdir() and (entry.uid, entry.gid, entry.mode & 0o7777) == (10001, 10001, 0o700)
        return None if good else "must be a 0700 folder of 10001"
    if name.startswith("work/"):
        return "must not be there: /work starts empty"
    if (entry.uid, entry.gid) != (0, 0):
        return "does not belong to root"
    if not entry.issym() and entry.mode & 0o7022:
        return "is writable for others or has a special bit"
    return None


def problems(
    image: tarfile.TarFile, service: Path, wheel: dict[str, bytes], architecture: str | None = None
) -> tuple[list[str], str]:
    """``wheel``: the files of pypdf as published. Returns what is wrong, and the package database."""

    def member(name: str) -> bytes:
        file = image.extractfile(name)
        if file is None:
            raise ValueError(name)
        return file.read()

    [manifest] = json.loads(member("manifest.json"))
    config = json.loads(member(manifest["Config"]))
    found = config_problems(config, architecture)
    if len(manifest["Layers"]) != 1:
        return [*found, "more than one layer: the image must start from nothing"], ""
    contents: dict[str, bytes] = {}
    links, folders = set(), set()
    with tarfile.open(fileobj=image.extractfile(manifest["Layers"][0])) as layer:
        for entry in layer:
            if entry.name in (".", "./", "/", ""):
                continue
            name = entry.name.removeprefix("./").rstrip("/")
            if not NAME.fullmatch(name) or {"", ".", ".."} & set(name.split("/")):
                found.append(f"unexpected name {entry.name!r}")
                continue
            problem = entry_problem(entry)
            if problem:
                found.append(f"{name} {problem}")
            if name in contents or name in folders:
                found.append(f"{name} is there twice")
            if entry.isdir():
                folders.add(name)
            elif entry.issym():
                links.add(name)
                contents[name] = entry.linkname.encode()
            elif entry.isfile():
                contents[name] = layer.extractfile(entry).read()  # type: ignore[union-attr]
    if "work" not in folders:
        found.append("work is missing")
    database = contents.pop(DATABASE, b"").decode()
    versions, owned, wrong = packages(database)
    found += wrong
    locked = dict(line.split() for line in read_lines(service / "parser-image/packages.lock"))
    if versions != locked:
        different = sorted(n for n in versions.keys() | locked.keys() if versions.get(n) != locked.get(n))
        found.append(f"packages differ from packages.lock: {different}")
    hashes = dict(line.split() for line in read_lines(service / "parser-image/packages.sha256"))
    if assemble.digest(database) != hashes.get(APK_NAMES.get(config.get("architecture"), "")):
        found.append(f"the package list differs from packages.sha256: {assemble.digest(database)}")
    # Not from a package: exactly these, with exactly these contents.
    wanted = ADDED | {
        f"{SITE}psc_evidence/{m}": (service / "src/psc_evidence" / m).read_bytes()
        for m in read_lines(service / "parser-image/modules.txt")
    }
    wanted |= {SITE + name: data for name, data in wheel.items()}
    compiled = {
        f"{folder}/__pycache__/{file.removesuffix('.py')}.cpython-314.pyc"
        for folder, _, file in (name.rpartition("/") for name in wanted)
        if file.endswith(".py")
    }
    for name in sorted(contents.keys() | wanted.keys() | owned.keys() | compiled):
        if name not in contents:
            found.append(f"{name} is missing")
        elif name in wanted:
            if contents[name] != wanted[name] or (name in links) != (name == "usr/bin/python"):
                found.append(f"{name} differs from the repository or from pypdf's wheel")
        elif name in owned:
            if digest(contents[name]) != owned[name]:
                found.append(f"{name} differs from its package")
        elif name not in compiled or name in links:  # compared with the sources by the test in the image
            found.append(f"{name} belongs to no package")
    programs = {n for n in contents if re.match(r"(usr/)?(local/)?s?bin/", n)}
    if programs != {f"usr/bin/{p}" for p in PROGRAMS}:
        found.append(f"the programs are {sorted(programs)}")
    return found, database


def scan_problems(report: dict[str, Any], locked: list[str]) -> list[str]:
    """Did the scanner recognise the system and list every package? That it knows weaknesses for this
    release is checked in the Makefile, with an old package."""
    release = next(line.split()[1] for line in locked if line.startswith("alpine-release ")).partition("-")[0]
    system = report.get("Metadata", {}).get("OS", {})
    found = []
    if (system.get("Family"), system.get("Name")) != ("alpine", release) or system.get("EOSL"):
        found.append(f"scan: the system is {system}, expected a supported alpine {release}")
    seen = {p["Name"] for r in report.get("Results", []) for p in r.get("Packages", [])}
    missing = {line.split()[0] for line in locked} | {"pypdf"}
    if missing - seen:
        found.append(f"scan: not looked at: {sorted(missing - seen)}")
    return found


def main(argv: list[str]) -> int:
    arguments = argparse.ArgumentParser()
    arguments.add_argument("image", type=Path)
    arguments.add_argument("--architecture")
    arguments.add_argument("--apk-database", type=Path)
    arguments.add_argument("--scan-report", type=Path)
    options = arguments.parse_args(argv[1:])
    try:
        if options.scan_report:
            locked = read_lines(SERVICE / "parser-image/packages.lock")
            found = scan_problems(json.loads(options.scan_report.read_text(encoding="utf-8")), locked)
        else:
            with zipfile.ZipFile(io.BytesIO(assemble.fetch("pypdf", SERVICE / "uv.lock"))) as archive:
                wheel = {name: archive.read(name) for name in archive.namelist() if not name.endswith("/")}
            with tarfile.open(options.image) as image:
                found, database = problems(image, SERVICE, wheel, options.architecture)
            if options.apk_database:
                options.apk_database.write_text(database, encoding="utf-8")
    except (OSError, ValueError, KeyError, StopIteration, tarfile.TarError, zipfile.BadZipFile) as error:
        print(f"parser image: {type(error).__name__}: {error}", file=sys.stderr)
        return 2
    for problem in found:
        print(f"parser image: {problem}")
    if not found:
        done = "the scanner saw every package" if options.scan_report else "exactly the expected files and settings"
        print(f"parser image: {done}")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
