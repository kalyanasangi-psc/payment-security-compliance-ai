"""Puts the parser image's file system together. Runs in the build stage of the Dockerfile only.

assemble.py image <root>   trims the packages apk has installed in <root> to packages.lock, and adds
                           pypdf, our modules, the user and /work
assemble.py tests <folder> the test runner's packages, for the test stage (never shipped)
assemble.py lists <folder> prints packages.sha256 from what apk has installed in <folder>/<architecture>

Standard library only.
"""

from __future__ import annotations

import hashlib
import io
import os
import re
import shutil
import subprocess  # noqa: S404 - runs the new Python in the new root, fixed arguments
import sys
import tomllib
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
USER = 10001
DATABASE = "lib/apk/db/installed"
# Of all programs these stay. The others train Tesseract, convert images or serve documentation.
PROGRAMS = {"python3", "python3.14", "tesseract"}
# Parts of Python that install software or have a user interface.
UNUSED = ("ensurepip", "idlelib", "pydoc_data", "tkinter", "turtledemo", "venv")
# Modules that create another interpreter, which would not have the parser's audit hook.
INTERPRETERS = "_interp*.so"
REMOVED = re.compile(
    rf"usr/bin/[^/]+|usr/lib/python3\.14/(({'|'.join(UNUSED)})/.+|lib-dynload/_interp[^/]+\.so)"
    r"|(etc/apk|var|(usr/)?lib/apk)/.+"
)
TEST_PACKAGES = ("iniconfig", "packaging", "pluggy", "pygments", "pytest")


def lines(name: str) -> list[str]:
    return [x for x in (HERE / name).read_text().splitlines() if x and not x.startswith("#")]


def trim(root: Path) -> None:
    """Removes every package that is not in packages.lock, and checks the versions of the others."""
    database = root / "usr/lib/apk/db/installed"
    if not database.exists():
        database = root / "lib/apk/db/installed"
    locked = dict(line.split() for line in lines("packages.lock"))
    kept, versions = [], {}
    for entry in database.read_text().strip().split("\n\n"):
        fields = dict(line.split(":", 1) for line in entry.splitlines() if line[:2] in ("P:", "V:"))
        if fields["P"] in locked:
            kept.append(entry)
            versions[fields["P"]] = fields["V"]
            continue
        folder = ""
        for line in entry.splitlines():
            if line.startswith("F:"):
                folder = line[2:]
            elif line.startswith("R:"):
                (root / folder / line[2:]).unlink(missing_ok=True)
    if versions != locked:
        for name in sorted(versions.keys() | locked.keys()):
            if versions.get(name) != locked.get(name):
                print(f"packages.lock: {name} {locked.get(name)}, but Alpine has {versions.get(name)}")
        sys.exit("packages.lock does not match (parser-image/README.md, Updating)")
    # Only the list of packages stays of apk: scanner and SBOM read it.
    for folder in (root / "etc/apk", root / "var", database.parent.parent):
        shutil.rmtree(folder, ignore_errors=True)
    database = root / DATABASE
    database.parent.mkdir(parents=True)
    database.write_text("\n\n".join(kept) + "\n\n")


def list_what_is_there(root: Path) -> None:
    """Takes the files that image() removed on purpose out of the packages' lists, so that the check can
    demand the rest. Any other missing file stops the build."""
    database = root / DATABASE
    out, folder, there = [], "", True
    for line in database.read_text().splitlines():
        if line.startswith("F:"):
            folder = line[2:]
        if line.startswith("R:"):
            name = f"{folder}/{line[2:]}"
            there = os.path.lexists(root / name)
            if not there and not REMOVED.fullmatch(name):
                sys.exit(f"{name} is missing")
        elif line[:2] not in ("a:", "Z:"):
            there = True
        if there:
            out.append(line)
    database.write_text("\n".join(out) + "\n")


def digest(database: str) -> str:
    """Of the packages' list, whatever the order in which apk wrote the packages."""
    entries = sorted(database.strip().split("\n\n"))
    return hashlib.sha256("\n\n".join(entries).encode()).hexdigest()


def fetch(name: str, lock: Path) -> bytes:
    """The package's wheel as uv.lock has it, checked against its hash."""
    [package] = [p for p in tomllib.loads(lock.read_text())["package"] if p["name"] == name]
    [entry] = [w for w in package["wheels"] if w["url"].endswith("-py3-none-any.whl")]
    if not entry["url"].startswith("https://files.pythonhosted.org/"):
        sys.exit(f"{name}: unexpected address")
    with urllib.request.urlopen(entry["url"], timeout=60) as answer:  # noqa: S310 - https, checked above
        data = answer.read()
    if "sha256:" + hashlib.sha256(data).hexdigest() != entry["hash"]:
        sys.exit(f"{name}: wrong hash")
    return data


def wheel(name: str, target: Path) -> None:
    with zipfile.ZipFile(io.BytesIO(fetch(name, HERE / "uv.lock"))) as archive:
        archive.extractall(target)


def only_packages(root: Path) -> None:
    trim(root)
    for program in (root / "usr/bin").iterdir():
        if program.name not in PROGRAMS:
            program.unlink()
    library = root / "usr/lib/python3.14"
    for unused in UNUSED:
        shutil.rmtree(library / unused, ignore_errors=True)
    for module in (library / "lib-dynload").glob(INTERPRETERS):
        module.unlink()
    list_what_is_there(root)


def image(root: Path) -> None:
    only_packages(root)
    library = root / "usr/lib/python3.14"
    (root / "usr/bin/python").symlink_to("python3")
    packages = library / "site-packages"
    wheel("pypdf", packages)
    for module in lines("modules.txt"):
        target = packages / "psc_evidence" / module
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(HERE / "src/psc_evidence" / module, target)
    # The file system is read-only at run time, so Python cannot keep compiled files itself.
    compile_all = (
        "-m",
        "compileall",
        "-q",
        "--invalidation-mode",
        "unchecked-hash",
        "/usr/lib/python3.14/site-packages",
    )
    subprocess.run(["chroot", str(root), "/usr/bin/python3", "-I", *compile_all], check=True)  # noqa: S603, S607
    (root / "etc/passwd").write_text(f"parser:x:{USER}:{USER}::/:/none\n")
    (root / "etc/group").write_text(f"parser:x:{USER}:\n")
    for folder, _, files in os.walk(root, topdown=False):
        for name in files:
            path = Path(folder, name)
            if not path.is_symlink():
                path.chmod(0o755 if path.stat().st_mode & 0o100 else 0o644)
        os.chmod(folder, 0o755)  # noqa: S103 - of root, readable for the program
        # Folders of removed packages, and /tmp and others that apk creates for everyone to write to.
        if folder != str(root) and not os.listdir(folder):
            os.rmdir(folder)
    work = root / "work"
    work.mkdir()
    work.chmod(0o700)
    os.chown(work, USER, USER)


def main(argv: list[str]) -> None:
    what, target = argv[1:]
    if what == "image":
        image(Path(target))
    elif what == "tests":
        for name in TEST_PACKAGES:
            wheel(name, Path(target))
    elif what == "lists":
        for root in sorted(Path(target).iterdir()):
            only_packages(root)
            print(root.name, digest((root / DATABASE).read_text()))
    else:
        sys.exit("image, tests or lists")


if __name__ == "__main__":
    main(sys.argv)
