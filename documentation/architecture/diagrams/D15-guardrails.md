# D15 — AI Security and Compliance Guardrail Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P09-S50, P09-S51, P09-S52; FR-GRD; ADR-0010, ADR-0018, ADR-0025; AR-09 |

```mermaid
flowchart TD
    IN["Chat, documents, tool outputs"] --> IG["Input guardrails<br/>injection heuristics, size, file checks"]
    IG --> DLP["DLP service"]
    DLP --> ORCH["LangGraph - proposes only"]
    ORCH --> KG["Knowledge guardrails<br/>approved sources, version, scope applied by Core retrieval"]
    KG --> GW["LLM gateway<br/>evidence never in system role"]
    GW --> RG["Reasoning guardrails<br/>schema, facts vs assumptions, uncertainty"]
    RG --> TOOL["Tool call with OBO token"]
    subgraph CORESIDE["Core - enforced independently of LangGraph and the LLM"]
        TA["Tool authorization<br/>allowlist, scope, params, approvals"]
        TS["Transition service"]
        RULE["Deterministic rules"]
        CG["Compliance guardrail engine<br/>scope, applicability, coverage, sufficiency, trust level, citations"]
        HR{"Human review required?"}
        REV["Reviewer queue"]
        WRITE["Status written in same transaction"]
    end
    TOOL --> TA
    TA -->|"status proposal"| TS
    TA -->|"model text"| SINK
    TA -->|"collection or testing"| EXEC["Collector or testing service"]
    EXEC --> DLP
    TS --> RULE --> CG --> HR
    HR -->|Yes| REV --> WRITE
    HR -->|No| WRITE
    SINK["Typed output sinks<br/>assistant message, clarification, narrative"] --> OG
    WRITE --> OG["Output guardrails<br/>DLP, sanitisation, no images or external refs, labels, restricted vocabulary"]
    OG --> OUT["Findings, reports, segment-checked chat stream"]
    IG -.-> AUD[("Audit + lineage")]
    TA -.-> AUD
    CG -.-> AUD
    REV -.-> AUD
    OG -.-> AUD
```
