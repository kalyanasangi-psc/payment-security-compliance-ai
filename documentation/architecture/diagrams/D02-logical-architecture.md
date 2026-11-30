# D02 — Level 1: Logical Product Architecture

| Status | DRAFT rev 2 — updated after architecture review · 2026-11-30 |
|---|---|
| Traceability | P03-S09 (five in-scope packs), P04 engines, P09-S50; ADR-0001, ADR-0020, ADR-0021, ADR-0025; AR-34 |

```mermaid
flowchart TB
    subgraph PRES["Presentation - static SPA"]
        CP["Customer area"]
        AP["Assessor and lab area"]
        AD["Administration area - admin hostname"]
    end
    subgraph EDGE["Edge and identity"]
        WAF["WAF + ALB, customer and admin listeners"]
        COG["Customer Cognito pool + federation"]
        WID["Workforce IdP for operators"]
    end
    subgraph CORE["Core SaaS backend - modular monolith"]
        TEN["Tenancy, memberships, IAM"]
        LIFE["Assessment lifecycle + guarded transitions"]
        ENG["13 product engines"]
        subgraph PACKF["Pack framework"]
            REG["Registry"]
            RULES["Rules runtime"]
            CCL["Common Control Library"]
            CATQ["Test catalogue + tool registry data"]
        end
        RET["Retrieval"]
        REV["Review and approvals"]
        CG["Compliance guardrails"]
        COM["Commercial + quotas"]
    end
    subgraph AI["AI orchestration - no tenant DB access"]
        GR["5 workflow graphs + verification graph"]
        GW["LLM gateway"]
        AIG["AI security guardrails"]
    end
    subgraph PACKS["Compliance Standard Packs"]
        DSS["PCI DSS"]
        MPOC["PCI MPoC"]
        PIN["PCI PIN"]
        SLC["PCI Secure SLC"]
        SSW["PCI Secure Software"]
        FUT["Future packs"]
    end
    subgraph EVC["Evidence collection"]
        PIPE["Quarantine, scan, microVM parse, DLP service"]
        COLL["Collectors in egress tier"]
    end
    subgraph TST["Security testing"]
        TCTL["Control plane: authorization, jobs"]
        TWK["Worker account: signed jobs only"]
    end
    subgraph DATA["Data"]
        PG["PostgreSQL + pgvector"]
        S3["S3 + per-tenant KMS"]
        SQS["SQS"]
        SM["Secrets Manager"]
    end
    PRES --> EDGE --> CORE
    AI -->|"tools with OBO token"| CORE
    CORE -->|"start / resume runs"| AI
    PACKS --> REG
    GW --> BED["Bedrock"]
    PIPE --> CORE
    COLL --> PIPE
    CORE --> TCTL
    TCTL -->|"signed job via queue"| TWK
    TWK -->|"results quarantine"| PIPE
    CORE --> DATA
    COLL --> SM
```
