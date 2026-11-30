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
    CORE->>CORE: Ownership proofs valid for every target?
    SG->>CORE: Sign authorization record with step-up
    AP->>CORE: Approve plan - different principal
    TO->>CORE: Approve intrusive profiles only
    CORE->>AUTH: Plan + approvals
    AUTH->>AUTH: Re-verify ownership, window, profile, licence
    AUTH->>WM: KMS-signed job via job queue
    WM->>WM: Verify signature, window, revocation list
    WM->>WRK: Start task, own SG with pinned IPs, no role
    WRK->>TGT: Run adapter profile via egress proxy
    TGT-->>WRK: Responses
    WRK->>WM: Results via presigned PUT to results quarantine
    WM->>AUTH: Status via status queue
    AUTH->>CORE: Job complete
    CORE->>CORE: Ingest results through scan, parse, DLP
    Note over CORE,WM: Kill switch - control queue, SG swapped to deny-all, tasks stopped
    Note over AUTH,WM: Missing proof, access or authorization records the test as Blocked
```
