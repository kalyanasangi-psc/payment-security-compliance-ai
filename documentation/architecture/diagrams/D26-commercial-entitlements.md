# D26 — Commercial SaaS and Entitlement Architecture

| Status | DRAFT — logical design, not a verified deployment · 2026-11-30 |
|---|---|
| Traceability | P10-S56, M-09, A-13; FR-COM, FR-PACK-05 |

```mermaid
flowchart LR
    ADMIN["Platform admin or partner"] --> PROV["Tenant provisioning<br/>residency, CMK, quotas"]
    PLAN["Plan catalogue<br/>per-pack, bundles, testing credits, trials"] --> SUB["Subscription"]
    PROV --> SUB
    SUB --> ENT["Entitlements<br/>packs, assessments, features, quotas"]
    ENT --> CHK["Entitlement checks in Core<br/>never alter conclusions or history"]
    CHK --> APP["Assessments, testing, AI usage"]
    APP --> MET["Usage metering<br/>tokens, storage, assessments, test jobs, runtime, tool licence cost"]
    MET --> AGG["Aggregation per tenant per period"]
    AGG --> BILL["Billing integration<br/>provider decided by Phase 8 ADR"]
    AGG --> COST["Per-tenant cost dashboard"]
    PART["Partner, reseller, assessor and lab organisations"] --> PROV
    SUB --> EXPIRY["Expiry: export and retention workflow"]
```
