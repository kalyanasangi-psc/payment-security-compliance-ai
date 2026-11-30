# D17 — Security Testing Network Isolation Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P08-S43, P08-S44, P08-S45, A-15, U-04; FR-TEST-06…10; ADR-0012; AR-02, AR-11, AR-25 |

```mermaid
flowchart LR
    subgraph CORE["Core account"]
        AUTHS["Authorization service + job signing key"]
        STQ[("Status queue")]
    end
    subgraph TACC["Testing account - no network route to core"]
        JQ[("Job queue")]
        CQ[("Control queue: cancel, revoke, kill")]
        WM["Worker manager<br/>verifies signatures offline"]
        subgraph PUBV["Phase 4a: public testing VPC"]
            T1["Task job 1, SG allows only its pinned IPs, no role"]
            T2["Task job 2, own SG"]
            PX["Per-job egress proxy sidecars<br/>host allowlist, redirect checks"]
            FW["Network Firewall + DNS Firewall<br/>outer deny of private ranges"]
            NAT["NAT, static egress IPs"]
        end
        subgraph TA["Phase 4b: tenant A testing VPC"]
            WA["Task A"]
            VPNA["VPN / peering / TGW A"]
        end
        subgraph TB["Phase 4b: tenant B testing VPC, same CIDR allowed"]
            WB["Task B"]
            VPNB["VPN / peering / TGW B"]
        end
        RQ[("Results quarantine")]
    end
    AUTHS --> JQ
    AUTHS --> CQ
    JQ --> WM
    CQ --> WM
    WM --> T1
    WM --> T2
    WM --> WA
    WM --> WB
    WM --> STQ
    T1 --> PX --> FW --> NAT --> PUB["Authorized public targets"]
    T2 --> PX
    WA --> VPNA --> CA["Customer A private targets"]
    WB --> VPNB --> CB["Customer B private targets"]
    T1 --> RQ
    WA --> RQ
```
