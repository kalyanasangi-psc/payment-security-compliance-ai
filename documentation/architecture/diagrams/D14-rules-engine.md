# D14 — Deterministic Rules Engine Architecture

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P06-S31, C-02; FR-RULE; ADR-0007 |

```mermaid
flowchart TB
    PACK["Signed pack: CEL rules + decision tables"] --> LOAD["Rule loader<br/>schema + metadata check, 17 fields"]
    LOAD --> STORE[("Rule versions")]
    REQ["Rule evaluation request<br/>assessment, requirement, rule set"] --> CTX["Fact resolver<br/>typed customer facts, evidence facts"]
    STORE --> EVAL["CEL evaluator + table engine<br/>sandboxed, no I/O"]
    CTX --> EVAL
    LIB["Approved extension functions<br/>platform-versioned"] --> EVAL
    EVAL --> RES["Result: pass, fail, not evaluable, needs review<br/>+ rationale"]
    RES --> LOG[("Rule evaluation log<br/>inputs, versions")]
    RES --> CG["Compliance guardrails"]
    AI["LangGraph via rules API"] --> REQ
    CORE["Core modules"] --> REQ
    DRAFT["AI-drafted rule"] --> APPROVE{"Qualified reviewer approved?"}
    APPROVE -->|No| HOLD["Stays Draft"]
    APPROVE -->|Yes| PACK
```
