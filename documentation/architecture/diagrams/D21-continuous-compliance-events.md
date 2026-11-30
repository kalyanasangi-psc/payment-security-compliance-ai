# D21 — Continuous Compliance Event Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P04-S24, P11-S58, P06-S30; FR-CONT, FR-PACK-10/11; ADR-0002, ADR-0025; AR-14 |

```mermaid
flowchart LR
    subgraph SRC["Event sources"]
        S1["Scheduled collectors"]
        S2["Architecture changes"]
        S3["Cloud config changes"]
        S4["App and dependency versions"]
        S5["Evidence updates and expiry"]
        S6["Security findings and test completion"]
        S7["Remediation completion"]
        S8["Standard, pack and rule updates"]
    end
    SRC --> BUS[("Common event model<br/>outbox to SQS")]
    BUS --> CORE["Core lifecycle service"]
    CORE --> KIND{"Event kind"}
    KIND -->|"standard, pack, rule"| IMPR["Impact report + migration proposal<br/>no automatic re-pinning"]
    IMPR --> MAPPR{"Migration approved by human?"}
    MAPPR -->|Yes| NEWV
    MAPPR -->|No| KEEP["Stay on pinned version, advisory shown if defect"]
    KIND -->|"environment and evidence"| IMP["Impact analysis<br/>components, requirements, evidence, tests, conclusions"]
    IMP --> SC{"Affects scope?"}
    SC -->|Yes| SCOPE["Scope and applicability re-evaluation"]
    SC -->|No| TGT["Targeted reassessment, Core starts graph runs"]
    SCOPE --> TGT
    TGT --> NEWV["New assessment version<br/>granted approvals preserved in history"]
    NEWV --> ALR["Alerts and notifications"]
    NEWV --> REV["Reviewer tasks for affected conclusions"]
```
