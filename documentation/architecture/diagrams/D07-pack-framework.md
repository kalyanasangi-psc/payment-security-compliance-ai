# D07 — Compliance Standard Pack Framework Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P02-S07 §7.1–7.2, FR-PACK-01…11; ADR-0007, ADR-0015, ADR-0025; AR-14, AR-17, AR-31 |

```mermaid
flowchart TB
    AUTH["Pack author + SDK"] --> BUNDLE["Pack bundle<br/>manifest, catalogue, rules, critical tags, evidence and test definitions,<br/>workflow and UI config, templates, datasets, licensing"]
    BUNDLE --> CLI["Validation CLI + regression harness"]
    CLI --> SRC{"Source register status Available?"}
    SRC -->|No| BLOCK["Rejected: BLOCKED source"]
    SRC -->|Yes| REVIEW["Two distinct qualified approvers"]
    REVIEW --> SIGN["Pack-signing service, separate key"]
    SIGN --> REG["Pack registry"]
    REG --> COMPAT["Compatibility, dependency and rules-runtime check"]
    COMPAT --> PUB["Published"]
    PUB --> ADV["Advisory - defect found<br/>flag pinned assessments, block completions, reviewer tasks"]
    ADV --> WD["Withdrawn"]
    PUB --> ENT["Tenant entitlements"]
    ENT --> ASMT["Assessment pins pack, rules runtime, knowledge, workflow versions"]
    PUB --> MIG["Migration proposal<br/>human-approved, creates new assessment version"]
    ASMT --> RUNTIME["Shared assessment runtime"]
```
