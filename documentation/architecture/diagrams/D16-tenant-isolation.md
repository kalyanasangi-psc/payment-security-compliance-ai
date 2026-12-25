# D16 — Multi-Tenant Data Isolation Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P09-S47, R-07; FR-IAM-03/04, FR-TEN-03; ADR-0005, ADR-0008, ADR-0009, ADR-0018, ADR-0021; AR-01, AR-08, AR-13, AR-21 |

```mermaid
flowchart TB
    IDP["Customer IdP"] --> COG["Cognito sign-in"]
    COG --> EXCH["Core BFF login<br/>IdP mapped to tenant server-side, HttpOnly session cookie + CSRF"]
    EXCH --> MEM["Membership check<br/>active tenant + scope + validity"]
    MEM --> TOK["Server-side session: user, active tenant, scope<br/>WebAuthn to enter non-home tenant"]
    TOK --> AZ["Core authorization<br/>RBAC + ABAC + SoD, per request"]
    OBO["AI tool call<br/>certificate-bound OBO + thread header"] --> AZ
    AZ --> TX["Core-only DB transaction<br/>SET LOCAL app.tenant_id"]
    TX --> RLS["FORCE RLS, fail closed if unset"]
    RLS --> PA[("Tenant A partition")]
    RLS --> PB[("Tenant B partition")]
    AZ --> RET["Retrieval predicates<br/>tenant + org + product + environment + assessment"]
    RET --> RLS
    AZ --> S3P["S3 tenant prefix + tenant key"]
    S3P --> KA["KMS key A + replica"]
    S3P --> KB["KMS key B + replica"]
    AZ --> QUE["Queue messages: server-set tenant, message group = tenant"]
    AZ --> CKP["Checkpoint threads minted by Core, tenant-encrypted"]
    AZ --> LOGS["Logs tagged by tenant, scrubbed"]
    AZ --> QUOTA["Per-tenant quotas and fair share"]
    NOCACHE["No shared cache at launch"]
    TESTS["Isolation suite incl. intra-tenant scope - release gate"] -.-> RLS
    TESTS -.-> RET
    TESTS -.-> S3P
```
