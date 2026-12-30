#!/usr/bin/env python3
"""Check the architecture-to-implementation matrix (AITM). Part of `make docs-check`.

The matrix says where each part of the target architecture is built, tested and missing. This finds
entries that no longer fit the repository: files that moved, unknown ids, a "verified" whose
requirement is not met, a box in the target diagram without a row, old numbers in the summary.
It cannot tell whether a statement is true; that is the work of a reviewer.

Usage: python3 tools/requirements/check_aitm.py [--counts]
"""

import csv
import re
import sys
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
REVIEW = ROOT / "documentation" / "review"
MATRIX = REVIEW / "ARCHITECTURE_CONFORMANCE_MATRIX.csv"
SUMMARY = REVIEW / "ARCHITECTURE_CONFORMANCE_MATRIX.md"
DIAGRAM = ROOT / "documentation" / "architecture" / "TARGET_ARCHITECTURE.svg"

STATUS = ("verified", "partial", "simulated", "scaffold", "missing", "blocked")
CONFORMANCE = ("conforms", "approved_deviation", "open_deviation", "not_built")
RUNTIME = ("local product", "tests only", "never")
BOXES = ("rect", "circle", "ellipse", "polygon")
CODEX = re.compile(r"not reviewed|(agreed|disputed) \d{4}-\d{2}-\d{2}( \(.+\))?")


def parts(text: str) -> list[str]:
    return [p.strip() for p in text.split(";") if p.strip()]


def rows(path: Path) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, strict=True))


def table(matrix: list[dict[str, str]]) -> str:
    """The table of the summary, one line per group."""
    lines = ["| Group | " + " | ".join(STATUS) + " | Total |", "|---" * (len(STATUS) + 2) + "|"]
    for group in [*dict.fromkeys(r["group"] for r in matrix), "**All**"]:
        chosen = [r for r in matrix if group in ("**All**", r["group"])]
        n = Counter(r["status"] for r in chosen)
        lines.append(f"| {group} | " + " | ".join(str(n[s]) for s in STATUS) + f" | {len(chosen)} |")
    return "\n".join(lines)


def problems(matrix: list[dict[str, str]]) -> list[str]:
    found = []
    coverage = {r["id"]: r["status"] for r in rows(REVIEW / "COVERAGE_MATRIX.csv")}
    plan = (REVIEW / "COVERAGE_ASSESSMENT.md").read_text(encoding="utf-8")
    known_work = set(re.findall(r"^\| \*{0,2}([A-GZ]\d+)\*{0,2} \|", plan, re.M))
    ids = [r["id"] for r in matrix]
    found += [f"{i}: used {n} times" for i, n in Counter(ids).items() if n > 1]
    for r in matrix:

        def bad(what: str, row: str = r["id"]) -> None:
            found.append(f"{row}: {what}")

        if None in r or None in r.values():
            bad("wrong number of columns")
            continue
        if not re.fullmatch(r"[A-Z]{2}-\d{2}", r["id"]):
            bad("the id must look like EN-01")
        for column, allowed in (("status", STATUS), ("conformance", CONFORMANCE), ("runtime", RUNTIME)):
            if r[column] not in allowed:
                bad(f"unknown {column} {r[column]!r}")
        if not CODEX.fullmatch(r["codex_review"]):
            bad(f"unknown codex_review {r['codex_review']!r}")
        if not r["architecture"]:
            bad("no reference to the architecture")
        for column in ("implementation", "verification"):
            for path in parts(r[column]):
                if not (ROOT / path).exists():
                    bad(f"{column}: {path} does not exist")
        for adr in re.findall(r"ADR-\d{4}", r["architecture"] + r["gap"]):
            if not list((ROOT / "documentation" / "decisions").glob(f"{adr}-*.md")):
                bad(f"{adr} does not exist")
        for req in parts(r["requirements"]):
            if req not in coverage:
                bad(f"requirement {req} is not in the coverage matrix")
            elif r["status"] == "verified" and coverage[req] != "Met locally":
                bad(f"is verified, but {req} is {coverage[req]!r}")
        for ref in re.findall(r"(?<![\w-])[A-Z]{2}-\d{2}\b", r["interfaces"] + " " + r["gap"]):
            if ref not in ids:
                bad(f"refers to {ref}, which has no row")
        for work in parts(r["next"]):
            if work not in known_work:
                bad(f"{work} is neither a backlog item nor a question in COVERAGE_ASSESSMENT.md")
        done = r["status"] == "verified"
        if done and not parts(r["requirements"]):
            bad("is verified, but names no requirement")
        if done and not (parts(r["implementation"]) and parts(r["verification"]) and r["runtime"] == "local product"):
            bad("is verified, but code, test or a real run is missing")
        if done == bool(r["gap"].strip()) or done == bool(parts(r["next"])):
            bad("a verified row has no gap and no next step, every other row has both")
        absent = r["status"] in ("missing", "blocked")
        if (absent and r["conformance"] not in ("not_built", "approved_deviation")) or (
            not absent and r["conformance"] == "not_built"
        ):
            bad("conformance does not fit the status")
    labels = []
    # Elements only: ElementTree leaves comments out, so a box that is commented out is not drawn.
    for shape in ElementTree.parse(DIAGRAM).iter():  # noqa: S314 - a file of this repository
        label = shape.get("data-aitm", "").strip()
        if label:
            labels.append(label)
        # A frame only groups boxes; everything else that is drawn is an element.
        elif shape.tag.rpartition("}")[2] in BOXES and not shape.get("data-frame", "").strip():
            found.append(f"the diagram has a box without data-aitm at x={shape.get('x')} y={shape.get('y')}")
    drawn = {i for label in labels for i in label.split()}
    found += [f"{i}: is in the diagram but has no row" for i in sorted(drawn - set(ids))]
    must = {i for i in ids if i[:2] in ("UI", "EN", "AG", "PK")}
    found += [f"{i}: is missing in the diagram" for i in sorted(must - drawn)]
    if table(matrix) not in SUMMARY.read_text(encoding="utf-8"):
        found.append("the table in the summary is old: put in the output of --counts")
    return found


def main() -> int:
    matrix = rows(MATRIX)
    if "--counts" in sys.argv[1:]:
        print(table(matrix))
        return 0
    found = problems(matrix)
    for f in found:
        print(f"FAIL {f}", file=sys.stderr)
    print(f"AITM: {len(matrix)} elements, {len(found)} problems")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
