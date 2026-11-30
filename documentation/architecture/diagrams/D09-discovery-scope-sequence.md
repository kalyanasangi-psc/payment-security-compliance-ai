# D09 — Customer Discovery and Scope Determination Sequence

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P01-S04 steps 5–15, P05-S25, P04-S14; FR-DISC, FR-ARCH, FR-SCOPE, FR-APPL |

```mermaid
sequenceDiagram
    autonumber
    actor CM as Compliance Manager
    participant UI as Portal
    participant CORE as Core backend
    participant AI as AI service
    participant EVS as Evidence service
    participant LLM as LLM gateway
    actor RV as Reviewer
    CM->>UI: Create assessment, select pack
    UI->>CORE: POST /assessments
    CORE->>AI: Start discovery run with OBO token
    CM->>UI: Upload architecture documents
    UI->>EVS: Pre-signed upload to quarantine
    EVS->>EVS: Scan, sandbox parse, DLP
    EVS->>CORE: Evidence records + provenance
    AI->>CORE: get_required_facts, search_customer_documents
    AI->>LLM: Extract facts - structured output
    LLM-->>AI: Candidate facts with citations
    AI->>CORE: save facts labelled declaration or inference
    AI-->>UI: Clarification questions in chat
    CM->>UI: Answers
    AI->>CORE: Build architecture version and profile
    CORE-->>CM: Profile for confirmation
    CM->>CORE: Confirm profile
    CORE->>AI: Resume - scope determination
    AI->>CORE: evaluate scope rules
    AI->>CORE: save scope decisions with justification
    CORE->>CORE: Compliance guardrail checks exclusions
    CORE-->>RV: Scope review task
    RV->>CORE: Approve or request revision
    CORE->>AI: Resume - applicability per requirement
    AI->>CORE: evaluate applicability rules, save decisions
    CORE-->>RV: N/A decisions for approval
```
