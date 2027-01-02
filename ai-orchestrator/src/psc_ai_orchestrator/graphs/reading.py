"""What both graphs read for a requirement, and the check of every quote against it.

The model gets a restricted view of evidence: its id, version, date, trust level and text. File names,
collectors and other metadata stay out: they are not needed to judge it and may name people or
companies. A requirement whose evidence is too long or cannot be read goes to a person. Of evidence that
is too long the model gets the best matching passages, marked as parts, and only to suggest answers: no
finding is drafted from a part.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from datetime import UTC, date, datetime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    Evidence,
    EvidenceRead,
    FoundGuidance,
    FoundPassages,
    GetEvidenceInput,
    GetRequirementInput,
    Guidance,
    Quote,
    Requirement,
    SearchAuthoritativeKnowledgeInput,
    SearchCustomerDocumentsInput,
)
from psc_ai_orchestrator.gateway.types import Data
from psc_ai_orchestrator.graphs.common import RunContext

MAX_TEXT = 60_000  # characters of evidence per requirement
MAX_PARTS = 20  # passages of evidence that is too long
GAP = "\n[...]\n"
MAX_GUIDANCE = 4
_WORD = re.compile(r"\b[^\W\d_]{2,}\b")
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
    complete: bool = True

    def data(self) -> Data:
        return Data(
            "evidence",
            "untrusted_tenant_content",
            {
                "evidenceId": self.evidence_id,
                "receivedAt": self.created_at,
                "trustLevel": self.trust_level,
                "text": self.text,
                **({} if self.complete else {"onlyParts": True}),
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


def names(quote: str, name: str) -> bool:
    """Whether the quote names it, in whole words and whatever the capitals."""
    return _stands(_one_line(quote).lower(), name.lower())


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


def _words(requirement: Requirement) -> str:
    """What to search for: the plain words of the requirement and of the questions the pack asks about it,
    so no identifier or search operator from a pack gets into a query."""
    words = [requirement.shortTitle, requirement.text or ""]
    for d in requirement.evidenceDefinitions:
        words += [d.title, *(q.text for q in d.questions)]
    return " ".join(_WORD.findall(" ".join(words)))[:2000]


def read_parts(
    ctx: RunContext, requirement: Requirement, evidence_ids: list[str], step: str
) -> list[Reading]:
    """The passages that fit the requirement best, of evidence too long to be read completely. A person
    takes over the requirement in any case; the parts only help with suggestions."""
    found = ctx.tools.call(
        ctx.thread_id,
        "search_customer_documents",
        SearchCustomerDocumentsInput(
            query=_words(requirement), requirementIds=[requirement.requirementId], k=MAX_PARTS
        ),
        FoundPassages,
        step=f"{step}|parts",
        log=ctx.log,
    ).data.chunks
    readings = []
    for evidence_id in evidence_ids:
        parts = [c for c in found if c.evidenceId == evidence_id]
        if not parts:
            continue
        record = ctx.tools.call(
            ctx.thread_id,
            "get_evidence",
            GetEvidenceInput(evidenceId=evidence_id),
            Evidence,
            step=f"{step}|parts|{evidence_id}",
            log=ctx.log,
        ).data
        if any(c.evidenceVersion != record.evidenceVersion for c in parts):
            continue  # replaced meanwhile
        trust = record.provenance.get("trustLevel")
        readings.append(
            Reading(
                evidence_id,
                record.evidenceVersion,
                record.createdAt,
                trust if isinstance(trust, str) else "unknown",
                GAP.join(c.text for c in sorted(parts, key=lambda c: c.page)),
                complete=False,
            )
        )
    return readings


def read_guidance(ctx: RunContext, pack: str, requirement: Requirement, step: str) -> list[Guidance]:
    """Sections of the pack's guidance about the requirement. Judging works without them, so a refusal
    that concerns only this search leaves them out."""
    try:
        return ctx.tools.call(
            ctx.thread_id,
            "search_authoritative_knowledge",
            SearchAuthoritativeKnowledgeInput(
                query=_words(requirement),
                packId=pack,
                requirementId=requirement.requirementId,
                k=MAX_GUIDANCE,
            ),
            FoundGuidance,
            step=f"{step}|guidance",
            log=ctx.log,
        ).data.chunks
    except ToolRefusedError as e:
        if e.status == 401 or e.code == "FORBIDDEN":
            raise
        return []


def guidance_data(guidance: list[Guidance]) -> list[Data]:
    return [
        Data(
            "guidance",
            "platform",
            g.model_dump(mode="json", include={"ref", "documentTitle", "heading", "text"}),
        )
        for g in guidance
    ]


def requirement_data(requirement: Requirement) -> list[Data]:
    """The requirement as the model sees it, and today's date (evidence gets too old)."""
    return [
        Data(
            "requirement",
            "platform",
            requirement.model_dump(
                mode="json",
                include={
                    "requirementId",
                    "packId",
                    "shortTitle",
                    "text",
                    "testingProcedures",
                    "evidenceDefinitions",
                },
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
