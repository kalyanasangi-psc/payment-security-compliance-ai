# D04 — Level 3: Detailed Component and Interface Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P12-S60, FR-API-01…03; ADR-0002, ADR-0005, ADR-0012, ADR-0018, ADR-0021; AR-01, AR-02, AR-19, AR-32 |

```mermaid
flowchart LR
    UI["Portal"] -->|"REST /api/v1, platform token"| CORE["Core backend"]
    UI -->|"chat stream via Core, SSE"| CORE
    CORE -->|"start / resume run, fresh OBO, mTLS"| AIS["AI service"]
    AIS -->|"tool API incl. search, OBO + mTLS"| CORE
    AIS -->|"Converse + embeddings, VPC endpoint"| BED["Bedrock"]
    AIS --> CKP[("Checkpoint DB, tenant-encrypted")]
    CORE -->|"outbox events"| Q1[("SQS domain events")]
    Q1 --> CORE
    Q1 --> EVS["Evidence service"]
    UI -->|"presigned POST, size policy"| QB[("S3 quarantine, unversioned")]
    QB --> EVS
    EVS -->|"DLP stage only: evidence API"| CORE
    EVS -->|"DLP stage only"| EB[("S3 evidence, tenant CMK")]
    CORE -->|"plan + authorization"| STS["Testing control plane"]
    STS -->|"signed job"| Q3[("Job queue, testing account")]
    STS -->|"cancel, revoke, kill"| Q4[("Control queue, testing account")]
    Q3 --> WM["Worker manager"]
    Q4 --> WM
    WM -->|"status"| Q5[("Status queue, core account")]
    Q5 --> STS
    WM -->|"presigned PUT"| RQ[("Results quarantine, testing account")]
    RQ -->|"pulled by ingestion"| EVS
    CORE --> PG[("PostgreSQL business + evidence + knowledge")]
```
