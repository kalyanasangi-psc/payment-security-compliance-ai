# D10 — Evidence Planning and Collection Sequence

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P04-S17, P07-S34…S39, P04-S21; FR-EVP, FR-ING, FR-COL, FR-PROV; ADR-0010, ADR-0023 |

```mermaid
sequenceDiagram
    autonumber
    participant AI as AI service
    participant CORE as Core backend
    actor EC as Evidence Contributor
    participant Q as Quarantine bucket
    participant PIPE as Scan + microVM parse
    participant DLP as DLP service
    participant COL as Collector - egress tier
    participant CAWS as Customer AWS
    AI->>CORE: get_applicable_requirements
    AI->>CORE: propose evidence requirements
    CORE->>CORE: Rules + guardrails, map existing evidence
    CORE-->>EC: Assigned request with due date
    EC->>Q: Presigned POST with size policy
    Q->>PIPE: Object ready
    PIPE->>PIPE: Malware scan, parse in Fargate task without role
    PIPE->>DLP: Parse output as data
    DLP->>DLP: Redact or reject, OCR, recogniser version
    DLP->>CORE: Evidence record, hash, provenance
    CORE->>COL: Collection job via SQS
    COL->>CAWS: AssumeRole with external ID, read-only
    CAWS-->>COL: Configuration metadata
    COL->>Q: Output into quarantine like any upload
    Q->>PIPE: Object ready
    PIPE->>DLP: Parse output
    DLP->>CORE: Evidence record, collector version, timestamps
    CORE->>AI: Resume run with fresh OBO
```
