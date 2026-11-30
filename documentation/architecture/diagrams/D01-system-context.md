# D01 — Level 0: Product System Context

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P03-S08, P03-S09, P01-S03; FR-TEN, FR-COL, FR-TEST, FR-ASR; ADR-0001 |

```mermaid
flowchart TB
    subgraph USERS["People"]
        CU["Customer users<br/>Compliance, Security, Product, Evidence contributors"]
        AS["Assessors and laboratories<br/>QSA, QPA, SSA, MPoC labs, pen testers"]
        OP["Platform operators<br/>Admin, Support"]
    end
    PLAT["Payment Security and Compliance AI Platform<br/>Central SaaS on AWS"]
    subgraph EXT["External systems"]
        IDP["Customer identity providers<br/>SAML / OIDC"]
        LLM["Amazon Bedrock<br/>Claude models"]
        MAIL["Email service"]
    end
    subgraph CUST["Authorized customer environments"]
        CAWS["Customer AWS accounts"]
        CDC["Customer data centers"]
        PUB["Public apps and APIs"]
        GIT["Git and CI/CD"]
        SCN["Customer-owned scanners"]
        DOCS["Enterprise document stores"]
    end
    CU --> PLAT
    AS --> PLAT
    OP --> PLAT
    PLAT --> IDP
    PLAT --> LLM
    PLAT --> MAIL
    PLAT -->|"read-only STS"| CAWS
    PLAT -->|"approved VPN, Phase 4b"| CDC
    PLAT -->|"authorized tests"| PUB
    PLAT -->|"OAuth / tokens, read-only"| GIT
    PLAT -->|"API import"| SCN
    PLAT -->|"scoped connectors"| DOCS
```
