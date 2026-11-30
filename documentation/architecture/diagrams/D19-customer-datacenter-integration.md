# D19 — Customer Data Center Integration Architecture

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P08-S44, P03-S08, C-03, U-04; FR-TEST-09, FR-TEST-12; ADR-0012 |

```mermaid
flowchart LR
    subgraph DC["Customer data center"]
        TGT["In-scope private targets"]
        SCN["Customer-owned scanners<br/>Tenable, Burp, Qualys"]
        CGW["Customer VPN gateway"]
        DOCS["Policies, reports, exports"]
    end
    subgraph PLAT["Platform"]
        IMP["Scanner result import<br/>Phase 3 / 4a"]
        UP["Manual evidence upload"]
        subgraph TACC["Testing account - Phase 4b"]
            TVPC["Tenant testing VPC"]
            VGW["Site-to-site VPN<br/>tenant-specific"]
            WRK["Isolated worker"]
        end
        FUT["Future: customer-hosted worker or evidence gateway<br/>interface only, not built"]
    end
    SCN -->|"API export, read-only token"| IMP
    DOCS --> UP
    WRK --> TVPC --> VGW --> CGW --> TGT
    NOTE["No connectivity from customer networks to the core application network"]
```
