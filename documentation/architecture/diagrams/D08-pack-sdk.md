# D08 — Compliance Pack SDK Extension Architecture

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P02-S07 §7.3, U-05, FR-PACK-06…08 |

```mermaid
flowchart LR
    subgraph DECL["Declarative providers - enabled"]
        P1["Standard Metadata"]
        P2["Requirement Catalogue"]
        P3["Discovery"]
        P4["Scope"]
        P5["Applicability"]
        P6["Evidence Requirement"]
        P7["Evidence Collection Mapping"]
        P8["Security Test Planning"]
        P9["Technical Validation"]
        P10["Deterministic Rule"]
        P11["Workflow Extension"]
        P12["UI Extension"]
        P13["Reporting"]
        P14["Assessor Approval"]
        P15["Cross-Standard Mapping"]
        P16["Migration"]
    end
    subgraph EXEC["Executable extensions - designed, disabled until needed"]
        X1["Signed extension package"]
        X2["Sandbox: no network, no evidence access, typed inputs only"]
    end
    SCH["JSON Schemas"] --> DECL
    DECL --> LOADER["Pack loader + schema validation"]
    X1 --> X2 --> LOADER
    LOADER --> SPI["Platform extension points<br/>typed interfaces only"]
    SPI --> CORE["Core modules"]
    SAMPLE["Sample pack + reference implementation"] --> LOADER
    COMPAT["Compatibility test suite"] --> LOADER
```
