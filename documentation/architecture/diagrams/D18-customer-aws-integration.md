# D18 — Customer AWS Integration Architecture

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P07-S36, R-02; FR-COL-03, FR-COL-04 |

```mermaid
sequenceDiagram
    autonumber
    actor CA as Customer AWS admin
    participant UI as Portal
    participant CORE as Core backend
    participant COL as AWS collector
    participant STS as AWS STS
    participant CACC as Customer account
    CA->>UI: Add AWS connection
    UI->>CORE: Create connection
    CORE-->>UI: Unique external ID + read-only role template, Terraform or CloudFormation
    CA->>CACC: Deploy role trusting platform collector principal with external ID
    CA->>UI: Submit role ARN
    CORE->>COL: Verify connection
    COL->>STS: AssumeRole with external ID and session policy, session tags tenant + connection
    STS-->>COL: Temporary credentials, short TTL
    COL->>CACC: sts:GetCallerIdentity, check account id matches declared account
    COL->>CACC: Read-only Describe and Get calls, no secret values
    CACC-->>COL: Configuration metadata
    COL->>CORE: Connection verified, capabilities discovered
    Note over CORE,COL: Role ARNs are never accepted from LLM tool parameters
```
