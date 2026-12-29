"""What both graphs read for a requirement, and the check of every quote against it.

The model gets a restricted view of evidence: its id, version, date, trust level and text. File names,
collectors and other metadata stay out: they are not needed to judge it and may name people or
companies. Text is given completely or not at all: a requirement whose evidence is too long or cannot be
read goes to a person, so nothing is judged on a part without anybody knowing.
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from datetime import UTC, date, datetime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    Evidence,
    EvidenceRead,
    GetEvidenceInput,
    GetRequirementInput,
    Quote,
    Requirement,
)
from psc_ai_orchestrator.gateway.types import Data
from psc_ai_orchestrator.graphs.common import RunContext

MAX_TEXT = 60_000  # characters of evidence per requirement
MIN_QUOTE = 8  # characters, unless the quote is a whole line


class IncompleteEvidenceError(Exception):
    """Not all text of the requirement's evidence could be read: a person takes over."""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


@dataclass(frozen=True, slots=True)
class Reading:
    evidence_id: str
    version: int
    created_at: str | None
    trust_level: str
    text: str

    def data(self) -> Data:
        return Data(
            "evidence",
            "untrusted_tenant_content",
            {
                "evidenceId": self.evidence_id,
                "receivedAt": self.created_at,
                "trustLevel": self.trust_level,
                "text": self.text,
            },
        )

    def holds(self, quote: str) -> bool:
        """Whether the quote stands in the text word for word; spaces and line breaks count as one
        space, and a quote may go over the end of a page. Single letters and parts of words stand in
        any text and say nothing: they are refused (all as in Core's own check)."""
        return holds(self.text, quote)


def holds(text: str, quote: str) -> bool:
    wanted = _one_line(quote)
    if not wanted:
        return False
    if len(wanted) < MIN_QUOTE and wanted not in map(_one_line, text.splitlines()):
        return False
    return _stands(_one_line(text), wanted)


def _stands(text: str, wanted: str) -> bool:
    at = text.find(wanted)
    while at >= 0:
        end = at + len(wanted)
        starts = at == 0 or not (text[at - 1].isalnum() and text[at].isalnum())
        ends = end == len(text) or not (text[end - 1].isalnum() and text[end].isalnum())
        if starts and ends:
            return True
        at = text.find(wanted, at + 1)
    return False


def evidence_read(readings: Iterable[Reading]) -> list[EvidenceRead] | None:
    """For Core: which versions the result rests on."""
    return [EvidenceRead(evidenceId=r.evidence_id, evidenceVersion=r.version) for r in readings] or None


def _one_line(text: str) -> str:
    return " ".join(text.split())


def run_refusal(e: ToolRefusedError) -> bool:
    """A refusal that concerns the run, not this piece of evidence."""
    return e.status == 401 or e.code in ("QUOTA_EXCEEDED", "FORBIDDEN")


def read_requirement(ctx: RunContext, pack: str, requirement_id: str, step: str) -> Requirement:
    return ctx.tools.call(
        ctx.thread_id,
        "get_requirement",
        GetRequirementInput(packId=pack, requirementId=requirement_id),
        Requirement,
        step=f"{step}|requirement",
        log=ctx.log,
    ).data


def read_evidence(ctx: RunContext, evidence_ids: list[str], step: str) -> list[Reading]:
    """All text of the evidence, or :class:`IncompleteEvidenceError`."""
    readings = []
    size = 0
    for evidence_id in evidence_ids:
        pages: list[str] = []
        first: Evidence | None = None
        total = 1
        while first is None or len(pages) < total:
            try:
                record = ctx.tools.call(
                    ctx.thread_id,
                    "get_evidence",
                    GetEvidenceInput(evidenceId=evidence_id, page=len(pages) + 1),
                    Evidence,
                    step=f"{step}|evidence|{evidence_id}|{len(pages) + 1}",
                    log=ctx.log,
                ).data
            except ToolRefusedError as e:
                if run_refusal(e):
                    raise
                raise IncompleteEvidenceError("EVIDENCE_UNREADABLE") from None
            first = first or record
            if len(record.content.excerpts) != 1 or record.evidenceVersion != first.evidenceVersion:
                raise IncompleteEvidenceError("EVIDENCE_UNREADABLE")
            excerpt = record.content.excerpts[0]
            total = excerpt.pages
            pages.append(excerpt.text)
            size += len(excerpt.text)
            if size > MAX_TEXT:
                raise IncompleteEvidenceError("EVIDENCE_TOO_LONG")
        trust = first.provenance.get("trustLevel")
        readings.append(
            Reading(
                evidence_id,
                first.evidenceVersion,
                first.createdAt,
                trust if isinstance(trust, str) else "unknown",
                "".join(pages),
            )
        )
    return readings


def requirement_data(requirement: Requirement) -> list[Data]:
    """The requirement as the model sees it, and today's date (evidence gets too old)."""
    return [
        Data(
            "requirement",
            "platform",
            requirement.model_dump(
                mode="json", include={"requirementId", "packId", "shortTitle", "text", "evidenceDefinitions"}
            ),
        ),
        Data("today", "platform", datetime.now(UTC).date().isoformat()),
    ]


def quotes_hold(quotes: list[Quote], readings: Mapping[str, Reading]) -> bool:
    return all(q.evidenceId in readings and readings[q.evidenceId].holds(q.quote) for q in quotes)


def is_date(value: str) -> bool:
    """A real day that is not in the future."""
    try:
        return date.fromisoformat(value) <= datetime.now(UTC).date()
    except ValueError:
        return False
