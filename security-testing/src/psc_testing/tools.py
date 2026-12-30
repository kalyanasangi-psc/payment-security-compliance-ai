"""The tools: how each is started, and what is kept of what it says (LLD §9.3).

Kept are the name of a finding, how severe it is and the path where it was seen. Requests, answers, cookies,
parameters and the text a tool quotes as proof are left out: they can hold a secret or a card number.
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlsplit

from psc_testing.containers import GATEWAY, GATEWAY_PORT, BlockedError, Template

MAX_FINDINGS = 500
_RISK = {"3": "high", "2": "medium", "1": "low", "0": "info"}
_SEVERITIES = ("critical", "high", "medium", "low", "info")
_UNPRINTABLE = re.compile(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2060-\u206f\ufeff]")


@dataclass(frozen=True)
class Target:
    host: str
    port: int
    trusted: str = field(default="", repr=False)  # the authority of the practice website's certificate

    @property
    def address(self) -> str:
        return f"https://{self.host}:{self.port}"


@dataclass
class Outcome:
    """``checks`` are the names of what was looked at without a finding."""

    version: str
    findings: list[dict[str, str]]
    checks: list[str]
    not_covered: list[str]


@dataclass(frozen=True)
class Tool:
    mode: str  # of the gateway
    template: Callable[[str], Template]
    given: Callable[[Target, int], bytes]
    read: Callable[[bytes, Target], Outcome]
    limits: tuple[str, ...]  # what the tool never looks at


def _object(raw: bytes) -> dict[str, Any]:
    try:
        found = json.loads(raw)
    except (ValueError, RecursionError):
        raise BlockedError("tool_failed") from None
    if not isinstance(found, dict):
        raise BlockedError("tool_failed")
    return found


def _text(value: object, limit: int) -> str:
    return _UNPRINTABLE.sub(" ", value).strip()[:limit] if isinstance(value, str) else ""


# ---------- Our own check ----------


def _web_check(image: str) -> Template:
    return Template(
        image=image,
        command=("-I", "-B", "/app/inside/web_check.py"),
        user="10002:10002",
        entrypoint="python3",
        memory=128,
        processes=32,
        cpus=1.0,
        tmpfs=(("/tmp", "rw,noexec,nosuid,nodev,size=1m,mode=1777"),),  # noqa: S108
    )


def _web_check_given(target: Target, _minutes: int) -> bytes:
    settings = {
        "gateway": [GATEWAY, GATEWAY_PORT],
        "host": target.host,
        "port": target.port,
        "trusted": target.trusted,
    }
    return json.dumps(settings).encode() + b"\n"


def _web_check_read(raw: bytes, _target: Target) -> Outcome:
    found = _object(raw)
    if not all(isinstance(found.get(k), list) for k in ("findings", "passed", "notChecked")):
        raise BlockedError("tool_failed")
    findings = []
    for item in found["findings"]:
        finding = {k: _text(item.get(k), 300) for k in ("rule", "severity", "title", "place")}
        if not finding["rule"] or finding["severity"] not in _SEVERITIES:
            raise BlockedError("tool_failed")
        findings.append(finding)
    checks = [_text(c, 100) for c in found["passed"]]
    missing = [_text(c, 200) for c in found["notChecked"]]
    if not findings and not checks:
        raise BlockedError("target_unavailable")
    return Outcome(_text(found.get("version"), 100), findings, checks, missing)


# ---------- OWASP ZAP ----------

# Reads the plan from its input, then works in memory only. Before the report come its exit code and what it
# said about its jobs; the rest of its messages is not kept.
_ZAP = (
    "cat > /work/plan.yaml && mkdir -p /work/home && "
    "/zap/zap.sh -Xmx640m -cmd -silent -dir /work/home "
    "-config network.connection.httpProxy.enabled=true "
    f"-config network.connection.httpProxy.host={GATEWAY} "
    f"-config network.connection.httpProxy.port={GATEWAY_PORT} "
    '-autorun /work/plan.yaml >/work/log 2>&1; echo "exit $?"; '
    "grep -aE '^(Job |Automation plan )' /work/log; echo REPORT; cat /work/report.json"
)
_TOOK = re.compile(r"Job (\S+) finished, time taken: (\d+):(\d\d):(\d\d)")
_MAX = re.compile(r"Job (\S+) set maxDuration = (\d+)")
_JOBS = {"passiveScan-config", "spider", "passiveScan-wait", "report"}


def _zap(image: str) -> Template:
    return Template(
        image=image,
        command=("-c", _ZAP),
        user="1000:1000",
        entrypoint="sh",
        memory=1536,
        processes=512,
        cpus=2.0,
        # Java loads small libraries that it unpacks itself.
        tmpfs=(
            ("/tmp", "rw,exec,nosuid,nodev,size=64m,mode=1777"),  # noqa: S108
            ("/work", "rw,noexec,nosuid,nodev,size=256m,mode=1777"),
        ),
    )


def _zap_given(target: Target, minutes: int) -> bytes:
    """An automation plan without attacks: look at the pages, follow links, report. JSON is YAML."""
    inside = re.escape(target.address) + "(/.*)?"
    context = {"name": "target", "urls": [target.address + "/"], "includePaths": [inside]}
    # Its own time is shorter than that of the job, so that there still is a report.
    spider = max(1, min(minutes - 2, 10))
    jobs: list[dict[str, Any]] = [
        {"type": "passiveScan-config", "parameters": {"scanOnlyInScope": True, "maxAlertsPerRule": 0}},
        {
            "type": "spider",
            "parameters": {
                "context": "target",
                "maxDuration": spider,
                "maxDepth": 5,
                "maxChildren": 50,
                "postForm": False,
                "processForm": False,
                "threadCount": 2,
            },
        },
        {"type": "passiveScan-wait", "parameters": {"maxDuration": 1}},
        {
            "type": "report",
            "parameters": {"template": "traditional-json", "reportDir": "/work", "reportFile": "report.json"},
        },
    ]
    parameters = {"failOnError": True, "failOnWarning": False, "progressToStdout": True}
    return json.dumps({"env": {"contexts": [context], "parameters": parameters}, "jobs": jobs}).encode()


def _zap_missing(said: str) -> list[str]:
    """What ZAP did not finish. A job that used up its time stopped early, and says so only by its time."""
    lines = said.splitlines()
    if lines[:1] != ["exit 0"] or "Automation plan succeeded!" not in lines:
        raise BlockedError("tool_failed")
    limits = {m[1]: int(m[2]) * 60 for m in map(_MAX.fullmatch, lines) if m}
    took = {m[1]: int(m[2]) * 3600 + int(m[3]) * 60 + int(m[4]) for m in map(_TOOK.fullmatch, lines) if m}
    if set(took) != _JOBS or set(limits) != {"spider", "passiveScan-wait"}:
        raise BlockedError("tool_failed")
    return [f"{job} ran out of time" for job, limit in limits.items() if took[job] >= limit - 1]


def _zap_read(raw: bytes, target: Target) -> Outcome:
    said, mark, report = raw.partition(b"\nREPORT\n")
    if not mark:
        raise BlockedError("tool_failed")
    missing = _zap_missing(said.decode("utf-8", "replace"))
    found = _object(report)
    sites = [s for s in found.get("site") or [] if isinstance(s, dict) and s.get("@host") == target.host]
    if not sites:
        raise BlockedError("target_unavailable")  # nothing was seen: that is no result
    findings = []
    for alert in (a for s in sites for a in s.get("alerts") or [] if isinstance(a, dict)):
        risk = _RISK.get(str(alert.get("riskcode")))
        if risk is None:
            raise BlockedError("tool_failed")
        paths = {urlsplit(str(i.get("uri"))).path or "/" for i in alert.get("instances") or []}
        for path in sorted(paths) or ["/"]:
            findings.append(
                {
                    "rule": "zap-" + _text(alert.get("alertRef") or alert.get("pluginid"), 50),
                    "severity": risk,
                    "title": _text(alert.get("name"), 300),
                    "place": _text(path, 300),
                }
            )
    findings.sort(key=lambda f: (_SEVERITIES.index(f["severity"]), f["rule"], f["place"]))
    if len(findings) > MAX_FINDINGS:
        # A shortened list would give a wrong number.
        missing.append("more findings than can be kept")
        del findings[MAX_FINDINGS:]
    return Outcome(_text(found.get("@version"), 100), findings, [], missing)


TOOLS: Mapping[str, Tool] = {
    "psc-web-check": Tool(
        "tunnel",
        _web_check,
        _web_check_given,
        _web_check_read,
        ("Pages other than the start page", "Weaknesses of the programs behind the website"),
    ),
    "zap": Tool(
        "http",
        _zap,
        _zap_given,
        _zap_read,
        (
            "Attacks of any kind: only pages that links lead to were read",
            "Pages behind a login or a form",
            "Pages more than five links away, and more than fifty links of one page",
            "The encryption between the website and its visitors",
        ),
    ),
}
