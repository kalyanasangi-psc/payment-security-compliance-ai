# D12 — Evidence Validation and Assessment Verification Sequence

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P04-S20, P04-S22, P04-S15, P09-S50, P09-S52; FR-VAL, FR-VER, FR-GRD-06; ADR-0025; AR-09, AR-16, AR-38 |

```mermaid
sequenceDiagram
    autonumber
    participant AI as Validation graph
    participant VG as Verification graph
    participant LLM as LLM gateway
    participant TS as Core transition service
    participant RULES as Rules runtime
    participant CG as Compliance guardrails
    actor RV as Reviewer
    AI->>LLM: Interpret unstructured evidence, cited
    LLM-->>AI: Structured assessment + citations
    AI->>TS: Propose status with evidence ids
    TS->>RULES: Deterministic checks, pinned rules runtime
    TS->>CG: Sufficiency, trust level, procedure types, citations
    CG-->>TS: Allowed status or downgrade or escalate
    TS->>TS: Write allowed status in same transaction
    alt Critical requirement or high-risk conclusion
        TS->>VG: Start verification run
        VG->>RULES: Re-run deterministic checks
        VG->>LLM: Separate verification prompts
        VG->>TS: Verification result
        TS-->>RV: Escalation task
        RV->>TS: Human decision + rationale
    end
    RV->>TS: Per-requirement acceptance before Satisfied is reported
    TS->>TS: Coverage engine blocks completion if gaps remain
```
