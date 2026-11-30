# D03 — Level 2: Component Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P03-S10, P04-S13…S24, C-05; ADR-0001, ADR-0005, ADR-0010, ADR-0021; AR-27, AR-34, AR-38 |

```mermaid
flowchart LR
    subgraph WEB["Web Portal - static"]
        UI["React SPA"]
    end
    subgraph CORE["Core SaaS Backend"]
        M1["tenancy + memberships"]
        M2["identity-access"]
        M3["assessment-lifecycle"]
        M4["architecture-model"]
        M5["compliance-intelligence"]
        M6["coverage"]
        M7["pack-registry"]
        M8["rules-runtime"]
        M9["evidence-metadata + provenance"]
        M10["validation"]
        M11["verification records"]
        M12["findings-remediation"]
        M13["reporting + render sandbox"]
        M14["review-approval"]
        M15["continuous"]
        M16["commercial + quotas"]
        M17["audit"]
        M18["compliance-guardrails"]
        M19["notification"]
        M20["retrieval"]
        M21["test-catalogue + tool-registry"]
        M22["test-planning"]
        M23["common-controls"]
        M24["connections + secrets"]
    end
    subgraph AIS["AI Orchestration Service"]
        A1["workflow graphs"]
        A2["verification graph"]
        A3["tool client"]
        A4["llm-gateway"]
        A5["ai-guardrails"]
        A6["indexing jobs"]
    end
    subgraph EVS["Evidence Collection Service - Python"]
        E1["upload + quarantine"]
        E2["malware scan"]
        E3["microVM parser tasks"]
        E4["DLP service"]
        E5["collectors - egress tier"]
    end
    subgraph STS["Security Testing Service"]
        T1["authorization + job signing"]
        T2["job manager"]
        T3["status + result intake"]
    end
    subgraph WRK["Testing account"]
        W1["worker manager"]
        W2["adapters + egress proxy"]
        W3["tools"]
    end
    UI --> CORE
    A3 --> CORE
    E4 --> M9
    E5 --> E1
    T2 --> W1
    W1 --> W2 --> W3
    T3 --> E1
    M22 --> M21
    M8 --> M7
    M6 --> M7
    M18 --> M3
    M20 --> M9
```
