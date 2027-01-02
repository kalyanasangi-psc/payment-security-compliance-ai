"""Graphs the AI service runs (ADR-0003 §3). Discovery, Scoping & Applicability, Planning & Collection,
Validation & Gaps, Verification and Reporting."""

from __future__ import annotations

import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any

from langgraph.graph import StateGraph

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.graphs import discovery, planning, reporting, scoping, validation_gaps, verification
from psc_ai_orchestrator.graphs.common import GraphState, RunContext

MAX_INPUT_EVIDENCE = 100
MAX_BATCH = 100


class InputError(ValueError):
    """The run input is not the graph's identifiers-only input."""


MAX_TRUNCATED_CHARS = 4000
_OVERFLOW = re.compile(r"^(0|[1-9][0-9]{0,8})$")


def _truncation(values: Mapping[str, str]) -> dict[str, Any]:
    """``evidenceTruncated`` (requirement ids in plan order whose evidence was cut) and
    ``evidenceTruncatedOverflow`` (present when that list did not fit): INTERNAL_TOOL_CONTRACTS §5."""
    listed = values.get("evidenceTruncated")
    overflow = values.get("evidenceTruncatedOverflow")
    if listed is None:
        if overflow is not None:
            raise InputError("evidenceTruncatedOverflow without evidenceTruncated")
        return {}
    if not listed or len(listed) > MAX_TRUNCATED_CHARS:
        raise InputError("evidenceTruncated must be 1 to 4000 characters")
    ids_ = listed.split(",")
    if not all(ids.is_identifier(i) for i in ids_) or len(set(ids_)) != len(ids_):
        raise InputError("evidenceTruncated must be unique requirement ids")
    if overflow is not None and _OVERFLOW.fullmatch(overflow) is None:
        raise InputError("evidenceTruncatedOverflow must be a non-negative decimal")
    return {"truncatedEvidence": ids_, "truncationOverflow": overflow is not None}


def _evidence_ids(values: Mapping[str, str]) -> list[str]:
    raw = values.get("evidenceIds", "")
    evidence = [e for e in raw.split(",") if e] if raw else []
    if len(evidence) > MAX_INPUT_EVIDENCE or not all(ids.is_uuid(e) for e in evidence):
        raise InputError("evidenceIds must be up to 100 comma-separated UUIDs")
    return list(dict.fromkeys(evidence))


def _batch(values: Mapping[str, str]) -> dict[str, Any]:
    """``requirementIds``: the part of the standard this run is for, chosen by Core."""
    raw = values.get("requirementIds")
    if raw is None:
        return {}
    wanted = raw.split(",")
    if not 0 < len(wanted) <= MAX_BATCH or not all(ids.is_identifier(i) for i in wanted):
        raise InputError("requirementIds must be 1 to 100 comma-separated requirement ids")
    if len(set(wanted)) != len(wanted):
        raise InputError("requirementIds must be unique")
    return {"inputRequirements": wanted}


def _validation_input(values: Mapping[str, str]) -> dict[str, Any]:
    if set(values) - {"requirementIds", "evidenceIds", "evidenceTruncated", "evidenceTruncatedOverflow"}:
        raise InputError("unexpected input key")
    return {"inputEvidence": _evidence_ids(values), **_batch(values), **_truncation(values)}


def _scoping_input(values: Mapping[str, str]) -> dict[str, Any]:
    if set(values) - {"requirementIds"}:
        raise InputError("unexpected input key")
    return _batch(values)


def _discovery_input(values: Mapping[str, str]) -> dict[str, Any]:
    if set(values) - {"evidenceIds"}:
        raise InputError("unexpected input key")
    return {"inputEvidence": _evidence_ids(values)}


def _verification_input(values: Mapping[str, str]) -> dict[str, Any]:
    if set(values) - {"requirementId", "evidenceIds", "evidenceTruncated"}:
        raise InputError("unexpected input key")
    requirement_id = values.get("requirementId", "")
    if not ids.is_identifier(requirement_id):
        raise InputError("a verification run needs a requirementId")
    truncation = _truncation(values)
    if truncation and truncation["truncatedEvidence"] != [requirement_id]:
        raise InputError("evidenceTruncated must name the run's requirement")
    return {"requirementId": requirement_id, "inputEvidence": _evidence_ids(values), **truncation}


def _no_input(values: Mapping[str, str]) -> dict[str, Any]:
    if values:
        raise InputError("unexpected input key")
    return {}


@dataclass(frozen=True, slots=True)
class GraphSpec:
    name: str
    version: str
    build: Callable[[], StateGraph[GraphState, RunContext, GraphState, GraphState]]
    initial: Callable[[Mapping[str, str]], dict[str, Any]]


GRAPHS: dict[tuple[str, str], GraphSpec] = {
    (discovery.NAME, discovery.VERSION): GraphSpec(
        discovery.NAME, discovery.VERSION, discovery.build, _discovery_input
    ),
    (scoping.NAME, scoping.VERSION): GraphSpec(scoping.NAME, scoping.VERSION, scoping.build, _scoping_input),
    (planning.NAME, planning.VERSION): GraphSpec(
        planning.NAME, planning.VERSION, planning.build, _scoping_input
    ),
    (reporting.NAME, reporting.VERSION): GraphSpec(
        reporting.NAME, reporting.VERSION, reporting.build, _no_input
    ),
    (validation_gaps.NAME, validation_gaps.VERSION): GraphSpec(
        validation_gaps.NAME, validation_gaps.VERSION, validation_gaps.build, _validation_input
    ),
    (verification.NAME, verification.VERSION): GraphSpec(
        verification.NAME, verification.VERSION, verification.build, _verification_input
    ),
}
