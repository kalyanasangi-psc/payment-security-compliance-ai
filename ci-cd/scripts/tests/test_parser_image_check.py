#!/usr/bin/env python3
"""Self-tests of parser_image_check.py: a correct image passes, each kind of deviation fails."""

from __future__ import annotations

import io
import json
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import parser_image_check as check  # noqa: E402

SITE = check.SITE
X = check.digest(b"x")
DATABASE = f"""P:musl
V:1.2-r0
L:MIT
F:lib
R:ld-musl.so.1
a:0:0:755
Z:{X}

P:python3
V:3.14-r0
F:usr/bin
R:python3
Z:{check.digest(b"python3.14")}
R:python3.14
Z:{X}

P:tesseract-ocr
V:5.5-r0
F:usr/bin
R:tesseract
Z:{X}
"""
WHEEL = {"pypdf/a.py": b"x", "pypdf-7.3.1.dist-info/METADATA": b"x"}


def file(name: str, data: bytes = b"x", **changes: Any) -> tuple[tarfile.TarInfo, bytes]:
    entry = tarfile.TarInfo(name)
    entry.size, entry.mode = len(data), 0o644
    for key, value in changes.items():
        setattr(entry, key, value)
    if entry.type != tarfile.REGTYPE:
        entry.size, data = 0, b""
    return entry, data


class ParserImageCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.service = Path(folder.name)
        (self.service / "parser-image").mkdir()
        (self.service / "src/psc_evidence").mkdir(parents=True)
        (self.service / "parser-image/packages.lock").write_text("# note\nmusl 1.2-r0\npython3 3.14-r0\ntesseract-ocr 5.5-r0\n")
        self.expect(DATABASE)
        (self.service / "parser-image/modules.txt").write_text("__init__.py\n")
        (self.service / "src/psc_evidence/__init__.py").write_text("ours")
        self.files = {
            e[0].name: e
            for e in [
                file("work", type=tarfile.DIRTYPE, mode=0o700, uid=10001, gid=10001),
                file("lib/ld-musl.so.1", mode=0o755),
                *(file(f"usr/bin/{p}", mode=0o755) for p in ("python3.14", "tesseract")),
                file("usr/bin/python3", type=tarfile.SYMTYPE, linkname="python3.14", mode=0o777),
                file("usr/bin/python", type=tarfile.SYMTYPE, linkname="python3", mode=0o777),
                file("lib/apk/db/installed", DATABASE.encode()),
                file(f"{SITE}psc_evidence/__init__.py", b"ours"),
                file(f"{SITE}psc_evidence/__pycache__/__init__.cpython-314.pyc"),
                file(f"{SITE}pypdf/a.py"),
                file(f"{SITE}pypdf-7.3.1.dist-info/METADATA"),
                file(f"{SITE}pypdf/__pycache__/a.cpython-314.pyc"),
                *(file(name, data) for name, data in check.ADDED.items() if name.startswith("etc/")),
            ]
        }
        self.config: dict[str, Any] = {
            "architecture": "amd64",
            "config": {
                "User": "10001:10001",
                "Entrypoint": ["python", "-I", "-m", "psc_evidence.pipeline.parser_task"],
                "Cmd": None,
                "Env": ["PATH=/usr/bin", "TMPDIR=/work"],
                "Volumes": {"/work": {}},
                "WorkingDir": "/",
            },
        }
        self.layers = 1

    def expect(self, database: str, name: str = "x86_64") -> None:
        text = f"# note\n{name} {check.assemble.digest(database)}\n"
        (self.service / "parser-image/packages.sha256").write_text(text)

    def problems(self, architecture: str | None = "amd64") -> list[str]:
        def pack(entries: list[tuple[tarfile.TarInfo, bytes]]) -> bytes:
            buffer = io.BytesIO()
            with tarfile.open(fileobj=buffer, mode="w") as archive:
                for entry, data in entries:
                    archive.addfile(entry, io.BytesIO(data))
            return buffer.getvalue()

        manifest = [{"Config": "config", "Layers": ["layer"] * self.layers}]
        image = pack(
            [
                file("manifest.json", json.dumps(manifest).encode()),
                file("config", json.dumps(self.config).encode()),
                file("layer", pack(list(self.files.values()))),
            ]
        )
        with tarfile.open(fileobj=io.BytesIO(image)) as archive:
            return check.problems(archive, self.service, WHEEL, architecture)[0]

    def add(self, name: str, data: bytes = b"x", **changes: Any) -> None:
        self.files[name] = file(name, data, **changes)

    def assert_found(self, text: str) -> None:
        self.assertTrue(any(text in p for p in self.problems()), self.problems())

    def test_a_correct_image_passes(self) -> None:
        self.assertEqual(self.problems(), [])

    def test_settings(self) -> None:
        good = dict(self.config["config"])
        for name, value in (
            ("User", "0"),
            ("User", ""),
            ("Entrypoint", ["sh"]),
            ("Cmd", ["x"]),
            ("Env", ["PATH=/usr/bin", "TMPDIR=/work", "PYTHONPATH=/work"]),
            ("Volumes", None),
            ("Volumes", {"/work/": {}}),
            ("ExposedPorts", {"80/tcp": {}}),
            ("WorkingDir", "/work"),
            ("Healthcheck", {"Test": ["CMD", "x"]}),
        ):
            with self.subTest(name=name, value=value):
                self.config["config"] = good | {name: value}
                self.assert_found(f"{name} is ")

    def test_the_architecture(self) -> None:
        self.config["architecture"] = "arm64"
        self.assert_found("built for arm64")
        self.expect(DATABASE, "aarch64")
        self.assertEqual(self.problems(None), [])

    def test_files_that_do_not_belong_there(self) -> None:
        good = dict(self.files)
        for name in (
            "bin/sh",
            "opt/tool",
            f"{SITE}requests/a.py",
            f"{SITE}psc_evidence/more.py",
            f"{SITE}psc_evidence/data.bin",
            f"{SITE}pypdf_more/a.py",
            f"{SITE}pypdf/more.so",
            f"{SITE}pypdf/__pycache__/more.cpython-314.pyc",
        ):
            with self.subTest(name=name):
                self.files = dict(good)
                self.add(name)
                self.assert_found(name)

    def test_a_shell_from_a_listed_package(self) -> None:
        self.add("lib/apk/db/installed", DATABASE.replace("R:tesseract", f"R:sh\nZ:{X}\nR:tesseract").encode())
        self.add("usr/bin/sh", mode=0o755)
        self.assert_found("the programs are")

    def test_owners_modes_and_kinds(self) -> None:
        good = dict(self.files)
        for changes, text in (
            ({"mode": 0o4755}, "special bit"),
            ({"mode": 0o757}, "writable"),
            ({"mode": 0o775}, "writable"),
            ({"uid": 10001}, "root"),
            ({"type": tarfile.LNKTYPE, "linkname": "usr/bin/python3"}, "neither"),
            ({"type": tarfile.CHRTYPE}, "neither"),
            ({"pax_headers": {"SCHILY.xattr.security.capability": "x"}}, "extended"),
        ):
            with self.subTest(changes=changes):
                self.files = dict(good)
                self.add("lib/ld-musl.so.1", **({"mode": 0o755} | changes))
                self.assert_found(text)
        self.files = dict(good)
        self.add("etc", type=tarfile.DIRTYPE, mode=0o1777)
        self.assert_found("etc is writable")

    def test_the_work_folder(self) -> None:
        for changes in ({"mode": 0o777}, {"uid": 0}, {"type": tarfile.SYMTYPE, "linkname": "etc"}):
            with self.subTest(changes=changes):
                right = {"type": tarfile.DIRTYPE, "mode": 0o700, "uid": 10001, "gid": 10001}
                self.add("work", **(right | changes))
                self.assert_found("work must be")
        self.add("work/x", uid=10001, gid=10001)
        self.assert_found("starts empty")
        del self.files["work/x"], self.files["work"]
        self.assert_found("work is missing")

    def test_names_that_lead_elsewhere(self) -> None:
        good = dict(self.files)
        for name in (f"{SITE}pypdf/../sitecustomize.py", "lib//a", "lib/./a", "lib/a\nb", "../a", "/etc/x"):
            with self.subTest(name=name):
                self.files = dict(good)
                self.add(name)
                self.assert_found("unexpected name")

    def test_changed_and_missing_files_of_packages(self) -> None:
        good = dict(self.files)
        for name in ("lib/ld-musl.so.1", "usr/bin/tesseract", f"{SITE}pypdf/a.py"):
            self.files = dict(good)
            self.add(name, b"changed", mode=0o755)
            self.assert_found(f"{name} differs")
            del self.files[name]
            self.assert_found(f"{name} is missing")
        self.files = dict(good)
        self.add("usr/bin/python3", type=tarfile.SYMTYPE, linkname="/work/python3")
        self.assert_found("usr/bin/python3 differs")
        self.files = dict(good)
        self.add(f"{SITE}pypdf/a.py", type=tarfile.SYMTYPE, linkname="x")
        self.assert_found("pypdf/a.py differs")

    def test_the_package_database(self) -> None:
        for change in (
            f"\nF:opt\nR:tool\nZ:{X}\n",  # belongs to nobody
            "\nP:musl\nV:1.2-r0\n",
            "\nP:a\nP:b\nV:1\n",
        ):
            with self.subTest(change=change):
                self.add("lib/apk/db/installed", (DATABASE + change).encode())
                self.assert_found("package database")

    def test_the_scan_report(self) -> None:
        locked = ["alpine-release 3.25.1-r0", "musl 1.2-r0"]
        names = ["alpine-release", "musl", "pypdf"]

        def scan(family: str = "alpine", name: str = "3.25.1", **more: Any) -> dict[str, Any]:
            return {
                "Metadata": {"OS": {"Family": family, "Name": name} | more},
                "Results": [{"Packages": [{"Name": n} for n in names]}],
            }

        self.assertEqual(check.scan_problems(scan(), locked), [])
        for report in (scan("none"), scan(name="3.24.0"), scan(EOSL=True), {}):
            self.assertTrue(check.scan_problems(report, locked))
        for name in list(names):
            names.remove(name)
            self.assertIn(name, str(check.scan_problems(scan(), locked)))
            names.append(name)

    def test_versions_and_contents(self) -> None:
        good = dict(self.files)
        self.add("lib/apk/db/installed", DATABASE.replace("5.5-r0", "5.4-r0").encode())
        self.assert_found("['tesseract-ocr']")
        for name in ("etc/passwd", f"{SITE}psc_evidence/__init__.py"):
            self.files = dict(good)
            self.add(name, b"changed")
            self.assert_found(f"{name} differs")
        self.files = dict(good)
        self.add("usr/bin/python", type=tarfile.SYMTYPE, linkname="/work/python")
        self.assert_found("usr/bin/python differs")

    def test_the_expected_hashes(self) -> None:
        """Somebody changes a file and its hash in the image's own database: only the repository can tell."""
        changed = DATABASE.replace(f"R:tesseract\nZ:{X}", f"R:tesseract\nZ:{check.digest(b'changed')}")
        self.add("lib/apk/db/installed", changed.encode())
        self.add("usr/bin/tesseract", b"changed", mode=0o755)
        [problem] = self.problems()
        self.assertIn("packages.sha256", problem)
        self.expect(changed)
        self.assertEqual(self.problems(), [])
        self.expect(changed, "aarch64")
        self.assert_found("packages.sha256")
        self.config["architecture"] = "riscv64"
        self.assert_found("packages.sha256")

    def test_the_order_of_packages_does_not_matter(self) -> None:
        self.add("lib/apk/db/installed", "\n\n".join(reversed(DATABASE.strip().split("\n\n"))).encode())
        self.assertEqual(self.problems(), [])

    def test_more_layers(self) -> None:
        self.layers = 2
        self.assert_found("more than one layer")

    def test_the_real_lists_are_read(self) -> None:
        self.assertEqual(len(check.read_lines(check.SERVICE / "parser-image/packages.lock")), 29)
        hashes = dict(line.split() for line in check.read_lines(check.SERVICE / "parser-image/packages.sha256"))
        self.assertEqual(set(hashes), set(check.APK_NAMES.values()))


if __name__ == "__main__":
    unittest.main()
