"""What every collector is and gives (LLD §8.2, FR-COL-02).

A collector gets one job with one credential and only reads. Its result is a small JSON file without a
time (Core records when it was read), so that unchanged settings give the same file. What it could not
read is listed as not read; it never turns into "not there".
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from typing import Any, ClassVar, Protocol

from psc_evidence.net.client import Answer, SafeClient, SourceError

VERSION = "psc-collector-1.0.0"
FORMAT = "psc-collected-1"
MAX_FILE = 2 * 1024 * 1024
_UNPRINTABLE = re.compile(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2060-\u206f\ufeff]")


@dataclass(frozen=True)
class Assignment:
    """One job as Core hands it over; ``capability`` is None to try the connection only."""

    provider: str
    base_url: str
    resource: str
    capability: str | None
    credential: str = field(repr=False)


@dataclass
class Findings:
    data: dict[str, Any] = field(default_factory=dict)
    not_read: list[dict[str, str]] = field(default_factory=list)

    def missing(self, part: str, reason: str) -> None:
        self.not_read.append({"part": part, "reason": reason})


@dataclass(frozen=True)
class Collected:
    content: bytes = field(repr=False)
    not_read: int


Reader = Callable[[SafeClient, str, Findings], None]


class Collector(Protocol):
    provider: ClassVar[str]
    readers: ClassVar[Mapping[str, Reader]]

    def client(self, job: Assignment, practice: frozenset[str]) -> SafeClient: ...

    def verify(self, client: SafeClient, resource: str) -> None: ...


def require(answer: Answer) -> Any:
    """The JSON of something without which the job makes no sense."""
    transient(answer)
    if answer.status in (401, 403):
        raise SourceError("access_refused")
    if answer.status in (404, 410):
        raise SourceError("not_found")
    if answer.status != 200:
        raise SourceError("unexpected_answer")
    return answer.json()


def transient(answer: Answer) -> None:
    """Something that is different in an hour ends the job; it is no finding about the system."""
    limited = answer.headers.get("x-ratelimit-remaining") == "0" or "retry-after" in answer.headers
    if answer.status == 429 or (answer.status == 403 and limited):
        raise SourceError("rate_limited")
    if answer.status >= 500:
        raise SourceError("source_unavailable")
    if answer.status == 401:
        raise SourceError("access_refused")


def optional(answer: Answer, part: str, findings: Findings) -> Any | None:
    """The JSON, or None with a note that this part was not read."""
    transient(answer)
    if answer.status == 200:
        return answer.json()
    findings.missing(part, "no_permission" if answer.status == 403 else "not_available")
    return None


def text(value: object, limit: int = 200) -> str | None:
    return _UNPRINTABLE.sub(" ", value)[:limit] if isinstance(value, str) else None


def number(value: object) -> int | None:
    return value if isinstance(value, int) and not isinstance(value, bool) else None


def records(value: object) -> list[dict[str, Any]]:
    if not isinstance(value, list) or not all(isinstance(v, dict) for v in value):
        raise SourceError("unexpected_answer")
    return value


def record(value: object) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise SourceError("unexpected_answer")
    return value


def collect(collector: Collector, job: Assignment, practice: frozenset[str]) -> Collected | None:
    """The file of a job, or None after trying a connection. Raises :class:`SourceError`."""
    client = collector.client(job, practice)
    if job.capability is None:
        collector.verify(client, job.resource)
        return None
    reader = collector.readers.get(job.capability)
    if reader is None:
        raise SourceError("internal_error")
    findings = Findings()
    reader(client, job.resource, findings)
    if not findings.data:  # nothing at all could be read: that is no evidence
        raise SourceError("access_refused")
    content = json.dumps(
        {
            "format": FORMAT,
            "source": {"system": job.provider, "resource": job.resource, "reads": job.capability},
            "collector": VERSION,
            "practiceData": job.base_url in practice,
            "data": findings.data,
            "notRead": findings.not_read,
        },
        ensure_ascii=False,
        indent=1,
        sort_keys=True,
        allow_nan=False,
    ).encode("utf-8", "replace")
    if len(content) > MAX_FILE:
        raise SourceError("too_large")
    return Collected(content, len(findings.not_read))
