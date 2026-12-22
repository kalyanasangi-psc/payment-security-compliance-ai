"""Release gate 18 (pack compatibility) report from `psc-pack compat` outputs.

Reads build/gate-reports/gate-18/<pack>.json (one per pack, written by `make packs`) and writes
build/gate-reports/gate-18.json: per pack its id@version, status and issue codes (never issue
messages), and `passed` when every pack passed. Standard library only; run with `python3 -I`.
Exit 0 when the report says passed, 1 otherwise, 2 on unreadable input.
"""

import json
import sys
from datetime import datetime, timezone
from pathlib import Path


def build(inputs: Path) -> dict:
    packs = []
    for path in sorted(inputs.glob("*.json")):
        data = json.loads(path.read_text(encoding="utf-8"))
        if data.get("tool") != "psc-pack" or data.get("command") != "compat":
            raise ValueError(f"not a psc-pack compat report: {path.name}")
        issues = data.get("issues") or []
        packs.append(
            {
                "pack": str(data.get("pack", "")),
                "status": str(data.get("status", "")),
                "issues": len(issues),
                "issueCodes": sorted({str(i.get("code", "")) for i in issues}),
            }
        )
    return {
        "gate": 18,
        "suite": "psc-pack compat",
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "packs": packs,
        "passed": bool(packs) and all(p["status"] == "pass" for p in packs),
    }


def main(argv: list[str]) -> int:
    inputs = Path(argv[1]) if len(argv) > 1 else Path("build/gate-reports/gate-18")
    output = Path(argv[2]) if len(argv) > 2 else Path("build/gate-reports/gate-18.json")
    try:
        report = build(inputs)
    except (OSError, ValueError) as exc:
        print(f"gate 18 report: {type(exc).__name__}", file=sys.stderr)
        return 2
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"gate 18: {len(report['packs'])} packs, passed={report['passed']}")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
