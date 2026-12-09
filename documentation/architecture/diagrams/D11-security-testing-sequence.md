# D11 — Security Test Planning and Execution Sequence

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P04-S18, P04-S19, P08-S40…S46, M-03; FR-STP, FR-TEST; ADR-0012, ADR-0022; AR-02, AR-10, AR-26 |

```mermaid
sequenceDiagram
    autonumber
    participant AI as Test Planning agent
    participant CORE as Core backend
    actor SG as Testing signatory
    actor AP as Plan approver
    actor TO as Platform testing ops
    participant AUTH as Authorization service
    participant WM as Worker manager
    participant WRK as Job task
    participant TGT as Authorized target
    AI->>CORE: propose test plan with test ids and target ids
    CORE->>CORE: Authority proofs valid per target kind - hostname L7 only, IP needs IP authority
    CORE->>CORE: Compute planDigest
    SG->>CORE: Sign planDigest with step-up bound to it
    AP->>CORE: Approve plan version - different principal, If-Match
    TO->>CORE: Approve intrusive profiles and IP targets
    CORE->>AUTH: Plan + approvals
    AUTH->>AUTH: Re-verify ownership, window, profile, licence
    AUTH->>WM: KMS-signed job via job queue
    WM->>WM: Verify JWS, jti cache, window, fresh signed revocation list
    WM->>WM: Create SGs, revoke defaults, read back, start per-job proxy task
    WM->>WRK: Start task, SG to proxy only, no task role
    WRK->>TGT: Run adapter profile through out-of-task proxy with Host and SNI pinning
    TGT-->>WRK: Responses
    WRK->>WM: Results via presigned POST under results/tenant/jobId
    WM->>AUTH: Status via status queue
    AUTH->>CORE: Job complete
    CORE->>CORE: Ingest results through scan, parse, DLP
    Note over CORE,WM: Kill switch - NACL deny and stateless firewall drop, bucket deny, stop tasks, break-glass path
    Note over AUTH,WM: Missing proof, access or authorization records the test as Blocked
```
