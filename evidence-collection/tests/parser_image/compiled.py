"""Compares the image's compiled Python files with their sources. Python itself does not (unchecked-hash),
and the check from outside cannot. Runs alone, before the tests, and without site-packages (``-I -S``), so
that none of the compared files takes part. The Python that compares is Alpine's, and the check from outside
has compared that with its hashes."""

import marshal
import sys
from pathlib import Path

SITE = Path("/usr/lib/python3.14/site-packages")

compared = 0
for compiled in SITE.rglob("*.pyc"):
    source = compiled.parent.parent / (compiled.name.removesuffix(".cpython-314.pyc") + ".py")
    expected = compile(source.read_bytes(), str(source), "exec", dont_inherit=True)
    if marshal.loads(compiled.read_bytes()[16:]) != expected:  # noqa: S302 - our own build
        sys.exit(f"{compiled} does not come from {source}")
    compared += 1
if not compared == len(list(SITE.rglob("*.py"))) > 50:
    sys.exit(f"{compared} compiled files: some are missing")
print(f"{compared} compiled files come from their sources")
