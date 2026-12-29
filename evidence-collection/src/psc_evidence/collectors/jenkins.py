"""Jenkins: jobs below one folder (or one job), how they ended, and the names of their steps.

Never read: build logs, the configuration of jobs (it may hold secrets), changes, and names of people.
Every request names the fields it wants, so Jenkins does not even send the rest.
"""

from __future__ import annotations

import base64
from collections.abc import Mapping
from datetime import UTC, datetime
from typing import Any, ClassVar

from psc_evidence.collectors.base import (
    Assignment,
    Findings,
    Reader,
    number,
    optional,
    record,
    records,
    require,
    text,
)
from psc_evidence.net.client import SafeClient, SourceError

JOBS = 100
STEP_JOBS = 40
# Jenkins leaves these out without saying so.
LIMITS = "Jobs that the connected user may not see are not listed"
_RUN = "lastCompletedBuild[number,result,timestamp]"
_FIELDS = f"name,_class,disabled,{_RUN}"


def _path(resource: str) -> list[str]:
    return [part for name in resource.split("/") for part in ("job", name)]


def _jobs(client: SafeClient, resource: str, findings: Findings) -> list[tuple[list[str], dict[str, Any]]]:
    """The jobs directly in the folder; for a single job, itself."""
    path = _path(resource)
    tree = f"{_FIELDS},jobs[{_FIELDS}]{{0,{JOBS + 1}}}"
    top = record(require(client.get([*path, "api", "json"], {"tree": tree})))
    if not isinstance(top.get("jobs"), list):
        return [(path, top)]
    listed = records(top["jobs"])
    if len(listed) > JOBS:
        findings.missing(f"jobs after the first {JOBS}", "too_many")
    jobs = []
    for job in listed[:JOBS]:
        name = job.get("name")
        if not isinstance(name, str) or not name:
            raise SourceError("unexpected_answer")
        if "lastCompletedBuild" not in job:  # a folder, or several branches
            findings.missing(f"folder {text(name)}", "connect_it_separately")
            continue
        jobs.append(([*path, "job", name], job))
    return jobs


def _day(value: object) -> str | None:
    millis = number(value)
    if millis is None:
        return None
    try:
        return datetime.fromtimestamp(millis / 1000, UTC).date().isoformat()
    except (ValueError, OverflowError, OSError):
        return None


def _list_jobs(client: SafeClient, resource: str, findings: Findings) -> None:
    jobs = []
    for _, job in _jobs(client, resource, findings):
        run = record(job.get("lastCompletedBuild") or {})
        jobs.append(
            {
                "job": text(job.get("name")),
                "switchedOff": job.get("disabled") is True,
                "lastRun": number(run.get("number")),
                "lastRunEnded": text(run.get("result"), 32),
                "lastRunDay": _day(run.get("timestamp")),
            }
        )
    findings.data = {"jobs": jobs, "limits": LIMITS}


def _steps(client: SafeClient, resource: str, findings: Findings) -> None:
    jobs = _jobs(client, resource, findings)
    if len(jobs) > STEP_JOBS:
        findings.missing(f"steps of the jobs after the first {STEP_JOBS}", "too_many")
    read: list[dict[str, Any]] = []
    for path, job in jobs[:STEP_JOBS]:
        name = text(job.get("name"))
        if not job.get("lastCompletedBuild"):
            read.append({"job": name, "lastRun": None, "steps": []})
            continue
        part = f"steps of {name}"
        found = optional(client.get([*path, "lastCompletedBuild", "wfapi", "describe"]), part, findings)
        if found is None:
            continue
        run = record(job["lastCompletedBuild"])
        steps = [
            {"step": text(s.get("name")), "ended": text(s.get("status"), 32)}
            for s in records(record(found).get("stages"))
        ]
        read.append({"job": name, "lastRun": number(run.get("number")), "steps": steps})
    if jobs and not read:
        return
    findings.data = {"jobs": read, "limits": LIMITS}


class Jenkins:
    provider: ClassVar[str] = "jenkins"
    readers: ClassVar[Mapping[str, Reader]] = {"jenkins.jobs": _list_jobs, "jenkins.steps": _steps}

    def client(self, job: Assignment, practice: frozenset[str]) -> SafeClient:
        basic = base64.b64encode(job.credential.encode("utf-8")).decode("ascii")
        return SafeClient(job.base_url, f"Basic {basic}", practice=practice)

    def verify(self, client: SafeClient, resource: str) -> None:
        record(require(client.get([*_path(resource), "api", "json"], {"tree": "name"})))
