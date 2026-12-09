# D20 — Data Flow and Trust Boundary Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P09-S47, P09-S49, P09-S53, R-01; ADR-0009, ADR-0010, ADR-0012, ADR-0021, ADR-0023; AR-03, AR-04, AR-32 |

```mermaid
flowchart LR
    subgraph TB0["TB0 Internet - untrusted"]
        U["User browser"]
        F["Uploaded files"]
    end
    subgraph TB1["TB1 Edge"]
        W["WAF + ALB"]
    end
    subgraph TB2["TB2 Quarantine"]
        Q[("Quarantine + intermediate buckets")]
    end
    subgraph TB2P["TB2P Parser microVMs - no role, no egress"]
        P["Parser tasks"]
    end
    subgraph TB2D["TB2D DLP service"]
        D["DLP"]
    end
    subgraph TB3["TB3 Core trusted zone"]
        C["Core backend"]
        DB[("Business, evidence, knowledge DB")]
        E[("Evidence bucket, tenant keys")]
        SM["Connector secrets"]
        LT[("LLM trace store")]
    end
    subgraph TB4["TB4 AI zone"]
        A["AI service"]
        CK[("Checkpoint DB")]
    end
    subgraph TB4C["TB4C Collector egress tier"]
        COL["Collectors"]
        PRX["SSRF-safe proxy"]
    end
    subgraph TB5["TB5 Model provider"]
        B["Bedrock"]
    end
    subgraph TB6["TB6 Testing account"]
        T["Worker manager + tasks"]
        RQ[("Results quarantine")]
    end
    subgraph TB7["TB7 Customer environments and SaaS"]
        X["Customer AWS, Git, Jenkins, document stores, public targets"]
    end
    subgraph TB8["TB8 Operations"]
        OPS["Operators via workforce IdP"]
        CI["CI deploy role"]
        LA[("Log archive, audit anchors")]
        MAIL["Email service"]
    end
    U -->|"TLS, session cookie + CSRF"| W --> C
    U -->|"chat via Core"| W
    F -->|"presigned POST"| Q --> P -->|"parse output"| Q
    Q -->|"parse output as data"| D -->|"cleaned only"| E
    D --> C
    C --> DB
    C --> LT
    C -->|"fresh OBO, mTLS"| A
    A -->|"tools incl. search"| C
    A --> CK
    A -->|"minimised, DLP-cleaned"| B
    C -->|"signed job via queue"| T
    T -->|"authorized traffic"| X
    T --> RQ -->|"pulled by ingestion"| Q
    C -->|"start collection"| COL
    SM -->|"read by Core only"| C
    C -->|"short-lived job credentials"| COL
    COL --> PRX --> X
    COL -->|"output"| Q
    OPS -->|"admin listener, JIT support"| C
    CI -->|"signed images"| C
    C --> LA
    C -->|"no evidence content"| MAIL
```
