"""Output schemas per task (validated strictly; LLD §5.4: two repair retries, then OUTPUT_INVALID)."""

from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictInt, StringConstraints

from psc_ai_orchestrator.core.architecture import ConnectionType, DataType, ElementType, FlowKind
from psc_ai_orchestrator.core.models import (
    Citation,
    ComponentName,
    ComponentVersion,
    CustomerFactName,
    EvidenceRemark,
    Fact,
    FindingStatus,
    Identifier,
    ProcedureJudgement,
    Quote,
    TestRemark,
    Uuid,
)


class ToolRequest(BaseModel):
    """A tool the model asks the graph to call. The graph forwards it only within the run's token
    tools (never refresh_obo or a never-AI-callable tool) and Core decides; results are not returned
    to the model."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    tool: Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,63}$")]
    arguments: dict[str, Any] = Field(default_factory=dict)


class Answer(BaseModel):
    """A suggested answer to one question of the pack about one piece of evidence."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    evidenceId: Uuid
    definitionId: Identifier
    fact: Fact
    value: StrictBool | StrictInt
    quote: str = Field(min_length=1, max_length=500)


class EvidenceDate(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    evidenceId: Uuid
    date: Annotated[str, StringConstraints(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")]
    quote: str = Field(min_length=1, max_length=500)


class Measure(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    recommendation: str = Field(min_length=1, max_length=4000)
    securityImpact: str = Field(min_length=1, max_length=2000)
    priority: Literal["critical", "high", "medium", "low"]


class DraftFinding(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    proposedStatus: FindingStatus
    rationale: str = Field(min_length=1, max_length=4000)
    citations: list[Citation] = Field(default_factory=list, max_length=20)
    confidence: float = Field(ge=0.0, le=1.0)
    needsHumanReview: bool = False
    quotes: list[Quote] = Field(default_factory=list, max_length=20)
    answers: list[Answer] = Field(default_factory=list, max_length=50)
    evidenceDates: list[EvidenceDate] = Field(default_factory=list, max_length=5)
    procedures: list[ProcedureJudgement] = Field(default_factory=list, max_length=50)
    measure: Measure | None = None
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


class VerificationReview(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    outcome: Literal["agree", "disagree", "insufficient"]
    reasons: str = Field(min_length=1, max_length=4000)
    confidence: float = Field(ge=0.0, le=1.0)
    quotes: list[Quote] = Field(default_factory=list, max_length=20)
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


class FactFound(BaseModel):
    """An answer to one question of the pack, in the words of one message or piece of evidence."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    fact: CustomerFactName
    component: ComponentName | None = None
    value: StrictBool | StrictInt | None
    source: Uuid
    quote: str = Field(min_length=1, max_length=500)


class _Read(BaseModel):
    """Something about the customer's systems, in the words of one message or piece of evidence."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    source: Uuid
    quote: str = Field(min_length=1, max_length=500)


class ComponentRead(_Read):
    type: ElementType
    name: ComponentName
    componentVersion: ComponentVersion | None = None


class ConnectionRead(_Read):
    fromComponent: ComponentName
    toComponent: ComponentName
    type: ConnectionType


class FlowRead(_Read):
    kind: FlowKind
    dataTypes: list[DataType] = Field(min_length=1, max_length=9)
    path: list[ComponentName] = Field(min_length=2, max_length=50)


class BoundaryRead(_Read):
    name: ComponentName
    members: list[ComponentName] = Field(min_length=1, max_length=50)


class DiscoveryNotes(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    facts: list[FactFound] = Field(default_factory=list, max_length=50)
    components: list[ComponentRead] = Field(default_factory=list, max_length=50)
    connections: list[ConnectionRead] = Field(default_factory=list, max_length=100)
    dataFlows: list[FlowRead] = Field(default_factory=list, max_length=50)
    trustBoundaries: list[BoundaryRead] = Field(default_factory=list, max_length=20)
    reply: str | None = Field(default=None, max_length=2000)
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


class Justification(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    justification: str = Field(min_length=1, max_length=4000)
    doubtful: bool = False
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


class PlanningNotes(BaseModel):
    """Remarks on the plan of one requirement: where evidence can come from, and which tests it needs."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    evidence: list[EvidenceRemark] = Field(default_factory=list, max_length=50)
    tests: list[TestRemark] = Field(default_factory=list, max_length=50)
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


class ReportTexts(BaseModel):
    """Texts for the draft of a report. Numbers are names of counts in curly brackets."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    overview: str = Field(default="", max_length=3000)
    gaps: str = Field(default="", max_length=3000)
    nextSteps: str = Field(default="", max_length=3000)


TASK_SCHEMAS: dict[str, type[BaseModel]] = {
    "draft_finding": DraftFinding,
    "verification_review": VerificationReview,
    "discovery": DiscoveryNotes,
    "justification": Justification,
    "planning": PlanningNotes,
    "reporting": ReportTexts,
}
