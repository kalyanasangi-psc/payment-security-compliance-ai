# D13 — Knowledge and RAG Architecture

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P06-S28, P06-S29, P06-S30; FR-KNOW; ADR-0005 rev 2, ADR-0006 |

```mermaid
flowchart LR
    subgraph SRC["Sources"]
        AUTHD["Licensed PCI SSC documents<br/>knowledge-base/authoritative"]
        TESTK["OWASP WSTG, ASVS, MASVS, MASTG"]
        TOOLK["Tool capability registry"]
        EXPK["Expert examples and datasets"]
        CUSTD["Tenant evidence"]
    end
    AUTHD --> REGK["Knowledge registration<br/>version, dates, licence, approval"]
    REGK --> CAT[("Structured requirement catalogue")]
    REGK --> AIDX[("Authoritative index<br/>schema: knowledge")]
    TESTK --> TIDX[("Testing knowledge index")]
    TOOLK --> TIDX
    EXPK --> XIDX[("Expert index")]
    CUSTD --> SBX["Sandbox parse + DLP"] --> EIDX[("Tenant evidence index<br/>schema: evidence, RLS")]
    CAT --> ENUM["Deterministic enumeration<br/>coverage, not RAG"]
    AIDX --> RET["Core retrieval module<br/>pgvector + FTS, RRF, tenant + ABAC predicates, tenant partitions"]
    TIDX --> RET
    XIDX --> RET
    EIDX --> RET
    RET --> CIT["Citation validator"]
    CIT --> GRAPH["LangGraph nodes"]
    ENUM --> GRAPH
```
