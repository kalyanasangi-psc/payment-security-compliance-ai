"""Typed inputs and outputs of the Phase 1 tools (``agent-tools.json``, availability implemented).

Graph-built calls are validated here before they are sent, and every answer is parsed into these
models; anything Core sends outside the contract is refused as a protocol error.
"""

from __future__ import annotations

from typing import Annotated, Literal

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    SerializerFunctionWrapHandler,
    StrictBool,
    StrictInt,
    StringConstraints,
    field_validator,
    model_serializer,
)

from psc_ai_orchestrator.core.architecture import ConnectionType, DataType, ElementType, FlowKind

Identifier = Annotated[
    str, StringConstraints(pattern=r"^(?![Aa][Rr][Nn]:)[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
]
Uuid = Annotated[
    str, StringConstraints(pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
]
Trust = Literal["platform", "untrusted_tenant_content"]


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")


# ---------- Inputs ----------


class Citation(_Strict):
    kind: Literal["evidence", "catalogue", "knowledge", "rule_evaluation"]
    ref: Identifier


class Quote(_Strict):
    """Words of a piece of evidence, unchanged; Core looks them up again."""

    evidenceId: Uuid
    quote: str = Field(min_length=1, max_length=500)


class EvidenceRead(_Strict):
    """A piece of evidence the model was given; Core refuses the result if it was replaced since."""

    evidenceId: Uuid
    evidenceVersion: int


class GetRequirementInput(_Strict):
    packId: Identifier
    requirementId: Identifier


class Page(_Strict):
    limit: int | None = Field(default=None, ge=1, le=100)
    cursor: Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{1,512}$")] | None = None


class GetApplicableRequirementsInput(_Strict):
    packId: Identifier | None = None
    status: (
        Literal[
            "undetermined",
            "applicable",
            "conditionally_applicable",
            "not_applicable_pending_approval",
            "not_applicable",
        ]
        | None
    ) = None
    page: Page | None = None


class GetEvidenceInput(_Strict):
    evidenceId: Uuid
    version: int | None = Field(default=None, ge=1, le=100000)
    page: int | None = Field(default=None, ge=1, le=200)


class SearchCustomerDocumentsInput(_Strict):
    query: str = Field(min_length=1, max_length=2000)
    requirementIds: list[Identifier] | None = Field(default=None, max_length=50)
    k: int | None = Field(default=None, ge=1, le=20)


class SearchAuthoritativeKnowledgeInput(_Strict):
    query: str = Field(min_length=1, max_length=2000)
    packId: Identifier | None = None
    requirementId: Identifier | None = None
    k: int | None = Field(default=None, ge=1, le=20)


class ValidateComplianceRuleInput(_Strict):
    requirementId: Identifier
    ruleTypes: list[Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,63}$")]] | None = Field(
        default=None, max_length=10
    )


FindingStatus = Literal[
    "satisfied",
    "not_satisfied",
    "insufficient_evidence",
    "missing_evidence",
    "conflicting_evidence",
    "specialist_review_required",
    "assessor_review_required",
    "blocked",
]


class ProcedureJudgement(_Strict):
    """What the evidence shows about one testing procedure of the requirement."""

    procedureId: Identifier
    result: Literal["met", "not_met", "not_shown"]
    evidenceIds: list[Uuid] = Field(default_factory=list, max_length=5)
    reason: str = Field(min_length=1, max_length=500)


class SaveDraftFindingInput(_Strict):
    requirementId: Identifier
    proposedStatus: FindingStatus
    rationale: str = Field(min_length=1, max_length=4000)
    citations: list[Citation] = Field(max_length=20)
    quotes: list[Quote] | None = Field(default=None, max_length=20)
    evidenceRead: list[EvidenceRead] | None = Field(default=None, max_length=20)
    procedures: list[ProcedureJudgement] | None = Field(default=None, max_length=50)


Fact = Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,63}$")]


class SuggestedAnswer(_Strict):
    fact: Fact
    value: StrictBool | StrictInt
    quote: str = Field(min_length=1, max_length=500)


class SuggestedDate(_Strict):
    date: Annotated[str, StringConstraints(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")]
    quote: str = Field(min_length=1, max_length=500)


class SaveAnswerSuggestionInput(_Strict):
    requirementId: Identifier
    evidenceId: Uuid
    evidenceVersion: int
    definitionId: Identifier
    answers: list[SuggestedAnswer] = Field(min_length=1, max_length=50)
    evidenceDate: SuggestedDate | None = None


class ProposeRemediationInput(_Strict):
    requirementId: Identifier
    recommendation: str = Field(min_length=1, max_length=4000)
    securityImpact: str = Field(min_length=1, max_length=2000)
    priority: Literal["critical", "high", "medium", "low"]


class RecordAiCallInput(_Strict):
    """What one model call used: counts, versions and its outcome, never a prompt or an answer."""

    requirementId: Identifier | None
    task: str
    model: str
    modelVersion: str
    promptVersion: str
    promptDigest: str
    tokensIn: int
    tokensOut: int
    costMicros: int
    attempts: int
    withheldUnits: int
    latencyMs: int
    outcome: str


class ProposeVerificationResultInput(_Strict):
    outcome: Literal["agree", "disagree", "insufficient"]
    finding: str | None = None  # what the opinion is about
    reasons: str = Field(min_length=1, max_length=4000)
    quotes: list[Quote] | None = Field(default=None, max_length=20)
    evidenceRead: list[EvidenceRead] | None = Field(default=None, max_length=20)


class GetChatMessagesInput(_Strict):
    pass


class GetCustomerFactsInput(_Strict):
    pass


CustomerFactName = Annotated[
    str, StringConstraints(pattern=r"^(environment|component)\.[a-z][a-z0-9_]{0,63}$")
]
# A name the customer uses, so with spaces; never an identifier for state or logs.
ComponentName = Annotated[
    str, StringConstraints(pattern=r"^(?![Aa][Rr][Nn]:)[A-Za-z0-9][A-Za-z0-9 ._:-]{0,127}$")
]


class GetPlanningBasisInput(_Strict):
    requirementId: Identifier


class EvidenceRemark(_Strict):
    definitionId: Identifier
    components: list[ComponentName] = Field(default_factory=list, max_length=20)
    reason: str = Field(min_length=1, max_length=1000)


class ProposeEvidenceRequirementsInput(_Strict):
    requirementId: Identifier
    items: list[EvidenceRemark] = Field(max_length=50)


class TestRemark(_Strict):
    __test__ = False  # not a test class
    testId: Identifier
    reason: str = Field(min_length=1, max_length=1000)


class CreateSecurityTestPlanInput(_Strict):
    requirementId: Identifier
    tests: list[TestRemark] = Field(min_length=1, max_length=50)


class FactSource(_Strict):
    kind: Literal["chat_message", "evidence"]
    ref: Uuid
    quote: str = Field(min_length=1, max_length=500)


class SaveCustomerFactsInput(_Strict):
    fact: CustomerFactName
    component: ComponentName | None = None
    value: StrictBool | StrictInt | None  # None: the customer does not know
    source: FactSource

    @model_serializer(mode="wrap")
    def _with_value(self, default: SerializerFunctionWrapHandler) -> dict[str, object]:
        return {**default(self), "value": self.value}  # sent even when it is null


ComponentVersion = Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9][A-Za-z0-9._+ -]{0,63}$")]


class ProposedComponent(_Strict):
    type: ElementType
    name: ComponentName
    componentVersion: ComponentVersion | None = None
    source: FactSource


class ProposedConnection(_Strict):
    from_: ComponentName = Field(alias="from")
    to: ComponentName
    type: ConnectionType
    source: FactSource

    @model_serializer(mode="wrap")
    def _from(self, default: SerializerFunctionWrapHandler) -> dict[str, object]:
        return {("from" if k == "from_" else k): v for k, v in default(self).items()}


class ProposedFlow(_Strict):
    kind: FlowKind
    dataTypes: list[DataType] = Field(min_length=1, max_length=9)
    path: list[ComponentName] = Field(min_length=2, max_length=50)
    source: FactSource


class ProposedBoundary(_Strict):
    name: ComponentName
    members: list[ComponentName] = Field(min_length=1, max_length=50)
    source: FactSource


class ProposeArchitectureVersionInput(_Strict):
    components: list[ProposedComponent] = Field(max_length=50)
    relationships: list[ProposedConnection] = Field(max_length=100)
    dataFlows: list[ProposedFlow] = Field(max_length=50)
    trustBoundaries: list[ProposedBoundary] = Field(max_length=20)


class AskClarificationInput(_Strict):
    fact: Annotated[
        str, StringConstraints(pattern=r"^(components|(environment|component)\.[a-z][a-z0-9_]{0,63})$")
    ]
    component: ComponentName | None = None


class PostAssistantMessageInput(_Strict):
    text: str = Field(min_length=1, max_length=8000)


class ProposeApplicabilityInput(_Strict):
    requirementId: Identifier
    status: Literal["applicable", "conditionally_applicable", "not_applicable", "undetermined"]
    justification: str = Field(min_length=1, max_length=4000)
    citations: list[Citation] = Field(max_length=20)


class ProposeScopeDecisionInput(_Strict):
    componentRef: ComponentName
    decision: Literal["in", "out"]
    justification: str = Field(min_length=1, max_length=4000)
    citations: list[Citation] = Field(max_length=20)


class RequestHumanReviewInput(_Strict):
    subjectRef: Identifier
    reason: str = Field(min_length=1, max_length=500)


class CompleteRunInput(_Strict):
    outcome: Literal["completed", "interrupted", "failed"]
    summary: str | None = Field(default=None, max_length=2000)
    # Requirements that need human review but whose review request Core did not accept (contract
    # change agreed with Core, 1.6b): every one of them, unique, at most 1000; omitted when none.
    unreviewedRequirements: list[Identifier] | None = Field(default=None, max_length=1000)
    # Only with failed: it says nothing about the requirements, Core may try them again later.
    stoppedBy: Literal["spending_limit", "model_unavailable"] | None = None

    @field_validator("unreviewedRequirements")
    @classmethod
    def _unique(cls, value: list[str] | None) -> list[str] | None:
        if value is not None and len(set(value)) != len(value):
            raise ValueError("unreviewedRequirements must be unique")
        return value or None


# ---------- Outputs ----------


class TestingProcedure(_Strict):
    procedureId: str
    procedureTypes: list[str]


class EvidenceQuestion(_Strict):
    fact: str
    type: Literal["boolean", "integer"]
    text: str


class EvidenceDefinition(_Strict):
    definitionId: str
    title: str
    validityDays: int
    questions: list[EvidenceQuestion]


class Requirement(_Strict):
    packId: str
    packVersion: str
    requirementId: str
    parentId: str | None = None
    level: int
    shortTitle: str
    critical: bool
    assessable: bool
    testingProcedures: list[TestingProcedure]
    text: str | None  # the standard's wording, only where the pack's licence permits it
    evidenceDefinitions: list[EvidenceDefinition]


class PlannedEvidence(_Strict):
    definitionId: str
    evidenceType: str | None
    targetComponentTypes: list[str]
    methods: list[str]
    state: Literal["received", "requested", "needed"]


class PackTest(_Strict):
    testId: str
    objective: str
    methodology: str
    needed: bool
    available: bool


class SystemComponent(_Strict):
    name: str
    type: str


class PlanningBasis(_Strict):
    evidence: list[PlannedEvidence]
    tests: list[PackTest]
    components: list[SystemComponent]


class GetReportBasisInput(_Strict):
    pass


class ReportCount(_Strict):
    name: str
    label: str
    value: int


class ReportGap(_Strict):
    requirementId: str
    title: str
    critical: bool
    gap: str
    measure: str | None


class ReportBasis(_Strict):
    results: str
    counts: list[ReportCount]
    gaps: list[ReportGap]
    more: bool


class SubmitReportNarrativeInput(_Strict):
    results: str  # those the text is about
    sectionId: Literal["overview", "gaps", "next_steps"]
    text: str = Field(min_length=1, max_length=3000)


class TextSaved(_Strict):
    textId: str


class RequirementStatus(_Strict):
    requirementId: str
    packId: str
    critical: bool
    applicability: str
    evidenceValidation: str
    finding: str
    proposedFinding: str | None  # waits for an assessor
    approval: str


class ApplicableRequirements(_Strict):
    items: list[RequirementStatus]
    nextCursor: str | None


class Excerpt(_Strict):
    page: int
    pages: int
    text: str


class EvidenceContent(_Strict):
    ref: str
    excerpts: list[Excerpt] = Field(max_length=1)  # the page asked for


class Evidence(_Strict):
    evidenceId: Uuid
    evidenceVersion: int
    createdAt: str | None = None
    provenance: dict[str, object]
    mappings: dict[str, object]
    content: EvidenceContent


class Passage(_Strict):
    """A part of cleaned evidence text found by a search; untrusted."""

    evidenceId: Uuid
    evidenceVersionId: Uuid
    evidenceVersion: int
    page: int
    text: str = Field(max_length=4000)


class FoundPassages(_Strict):
    chunks: list[Passage] = Field(max_length=20)


class Guidance(_Strict):
    """A section of the pack's guidance; explains a requirement and is never evidence."""

    ref: Identifier
    documentTitle: str = Field(max_length=500)
    documentVersion: str = Field(max_length=32)
    heading: str = Field(max_length=500)
    text: str = Field(max_length=4000)


class FoundGuidance(_Strict):
    chunks: list[Guidance] = Field(max_length=20)


class RuleResult(_Strict):
    ruleId: str = Field(max_length=128)
    ruleVersion: str = Field(max_length=32)
    ruleType: str = Field(max_length=64)
    result: str = Field(max_length=32)
    rationale: str | None = Field(default=None, max_length=2000)


class RuleResults(_Strict):
    results: list[RuleResult]


class Violation(_Strict):
    code: str = Field(max_length=64)
    message: str = Field(max_length=500)


class ProposalVerdict(_Strict):
    verdict: Literal["allowed", "downgraded", "escalated"]
    resultingValue: str = Field(max_length=64)
    reviewId: Uuid | None = None
    violations: list[Violation] = Field(default_factory=list)


class ChatMessage(_Strict):
    messageId: Uuid
    role: Literal["person", "assistant"]
    text: str
    fact: str | None = None  # what a question of the assistant asks for
    component: str | None = None


class ChatMessages(_Strict):
    messages: list[ChatMessage] = Field(max_length=100)
    more: bool


class CustomerQuestion(_Strict):
    fact: CustomerFactName
    type: Literal["boolean", "integer"]
    text: str


class KnownFact(_Strict):
    fact: CustomerFactName
    state: Literal["missing", "to_confirm", "confirmed", "unknown", "contradiction"]
    value: StrictBool | StrictInt | None  # only of a confirmed fact


class ComponentFacts(_Strict):
    component: ComponentName
    scopeResult: Literal["in_scope", "investigate", "undetermined"]
    decided: bool
    facts: list[KnownFact]


class CustomerFacts(_Strict):
    questions: list[CustomerQuestion]
    componentsQuestion: str | None
    environment: list[KnownFact]
    components: list[ComponentFacts]


class FactSaved(_Strict):
    saved: bool


class ArchitectureProposed(_Strict):
    architectureVersionId: Uuid | None  # None: nothing new, or a person has to decide first


class QuestionAsked(_Strict):
    questionId: Uuid


class MessagePosted(_Strict):
    messageId: Uuid


class ScopeProposed(_Strict):
    scopeDecisionId: Uuid
    decision: Literal["in", "out"]
    approvalState: str = Field(max_length=64)
    reviewId: Uuid | None = None


class VerificationRecorded(_Strict):
    verificationId: Uuid
    outcome: Literal["agree", "disagree", "insufficient"]
    reviewId: Uuid | None


class ReviewRequested(_Strict):
    reviewId: Uuid


class SuggestionSaved(_Strict):
    suggestionId: Uuid


class AiCallRecorded(_Strict):
    recorded: bool


class RunCompleted(_Strict):
    runStatus: Literal["completed", "interrupted", "failed"]
    nextState: str = Field(max_length=64)


class Refreshed(_Strict):
    token: str = Field(max_length=8192)
    expiresAt: str
    tools: list[str]


class Envelope[T: BaseModel](BaseModel):
    """``{trust, data}``: tenant-derived content is always ``untrusted_tenant_content``."""

    model_config = ConfigDict(extra="forbid", frozen=True, regex_engine="python-re")
    trust: Trust
    data: T
