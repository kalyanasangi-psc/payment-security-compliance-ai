# D23 — CI/CD and Secure Software Supply Chain Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P13-S65, P13-S66, R-14; NFR-MNT-05/07, NFR-SEC-10; ADR-0015; AR-31 |

```mermaid
flowchart LR
    DEV["Developer + Claude Code"] --> PR["Pull request<br/>branch protection, review, security review for sensitive paths"]
    PR --> J["Jenkins, ephemeral agents"]
    J --> B["Build"]
    B --> T["Unit, integration, contract, E2E"]
    T --> SAST["SAST"]
    SAST --> SCA["SCA + licence gate"]
    SCA --> SBOM["SBOM"]
    SBOM --> SEC["Secret scan"]
    SEC --> IMG["Container + IaC scan"]
    IMG --> SIGN["Sign with image key - CI role only"]
    SIGN --> ECR[("ECR by digest")]
    ECR --> STG["Deploy to staging"]
    STG --> DAST["DAST + AI eval + isolation suite"]
    DAST --> GATE{"Release gates pass + approval?"}
    GATE -->|Yes| PROD["Production, policy-controller verifies signer identity"]
    GATE -->|No| STOP["Blocked"]
    PROD --> RB["Rollback by previous digest"]
    PK["Pack repository"] --> PV["Pack validation + regression harness"]
    PV --> PA["Two distinct approvers recorded"]
    PA --> PSS["Pack-signing service, separate account and key"]
    PSS --> REG["Pack registry verifies pack key"]
```
