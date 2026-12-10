"""Output schemas per task (validated strictly; LLD §5.4: two repair retries, then OUTPUT_INVALID)."""

from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from psc_ai_orchestrator.core.models import Citation, FindingStatus


class ToolRequest(BaseModel):
    """A tool the model asks the graph to call. The graph forwards it only within the run's token
    tools (never refresh_obo or a never-AI-callable tool) and Core decides; results are not returned
    to the model."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    tool: Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,63}$")]
    arguments: dict[str, Any] = Field(default_factory=dict)


class DraftFinding(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    proposedStatus: FindingStatus
    rationale: str = Field(min_length=1, max_length=4000)
    citations: list[Citation] = Field(default_factory=list, max_length=20)
    confidence: float = Field(ge=0.0, le=1.0)
    needsHumanReview: bool = False
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


class VerificationReview(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    outcome: Literal["agree", "disagree", "insufficient"]
    reasons: str = Field(min_length=1, max_length=4000)
    confidence: float = Field(ge=0.0, le=1.0)
    toolRequests: list[ToolRequest] = Field(default_factory=list, max_length=3)


TASK_SCHEMAS: dict[str, type[BaseModel]] = {
    "draft_finding": DraftFinding,
    "verification_review": VerificationReview,
}
