# D25 — Assessor and Laboratory Collaboration Workflow

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P10-S55, M-08, A-08, C-04, C-09; FR-ASR, FR-REV |

```mermaid
flowchart TD
    INV["Customer invites assessor organisation"] --> VER{"Qualification verified by platform admin?<br/>manual check, expiry date"}
    VER -->|No| DENY["Access denied"]
    VER -->|Yes| IND["Independence declaration recorded"]
    IND --> ASG["Assignment to assessment<br/>time-limited access"]
    ASG --> RVQ["Requirement-level review queue"]
    RVQ --> ACT{"Reviewer action"}
    ACT -->|Request evidence| REQ["Evidence request to customer"] --> RVQ
    ACT -->|Comment| CMT["Comment thread"] --> RVQ
    ACT -->|Accept or reject AI finding| DEC["Decision + rationale"]
    ACT -->|Independent finding| IFD["Assessor finding"]
    ACT -->|Approve scope, applicability, test plan| APR["Approval record, SoD checked"]
    LAB["Lab reviewer uploads evaluation status and findings<br/>tracking only"] --> RVQ
    DEC --> SO{"All required approvals complete?"}
    IFD --> SO
    APR --> SO
    SO -->|No| RVQ
    SO -->|Yes| SIGN["Assessor sign-off"]
    SIGN --> RPT["Assessor-reviewed report<br/>official templates only if rights confirmed, draft watermark until sign-off"]
    RPT --> EXP["Authorized export with signed manifest"]
    ASG --> EXPIRE["Access expires automatically"]
```
