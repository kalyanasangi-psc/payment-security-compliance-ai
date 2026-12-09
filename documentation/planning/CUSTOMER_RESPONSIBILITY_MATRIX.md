# Customer Responsibility Matrix (draft)

| Field | Value |
|---|---|
| Status | **DRAFT — required by ADR-0027 before the first pilot. Not a contractual document.** To be finalised with legal and the platform's TPSP scope assessment. |
| Version | 0.1 · 2026-11-30 |
| Sources | P09-S49 (platform PCI scope), P08-S45, P07-S36, ADR-0009, ADR-0012, ADR-0022, ADR-0023, ADR-0027 |

Legend: **P** = platform operator responsible · **C** = customer responsible · **S** = shared (each party's part stated).

| Area | Responsibility | Platform does | Customer does |
|---|---|---|---|
| Platform infrastructure security | P | Secures cloud accounts, networks, workloads, keys, patching, monitoring | — |
| Tenant isolation | P | Enforces isolation across all stores and channels | — |
| Customer identity provider | S | Maps IdP to tenant; enforces step-up for privileged actions | Secures its IdP, MFA, joiner/mover/leaver |
| User and role assignment in the tenant | C | Provides roles, SoD checks | Assigns least-privilege roles, reviews access |
| Uploaded content | S | Scans, sandboxes, DLP-cleans, rejects prohibited data | Does not upload cardholder data or secrets; follows upload warnings |
| AWS read-only roles | S | Unique external ID, read-only templates, no secret retrieval | Deploys and scopes the role; removes it when no longer needed |
| Other connector credentials | S | Stores per connection under tenant key; never exposes to AI | Issues least-privilege tokens; rotates/revokes |
| Target ownership and testing authority | C | Verifies proofs; enforces authorization | Proves ownership; obtains third-party authorization where needed; signs authorization |
| Testing windows and impact | S | Non-destructive defaults; rate limits; kill switch | Chooses windows; informs its operations teams and providers; uses emergency stop if needed |
| Assessment conclusions | S | Deterministic guards, verification, labelled readiness outputs | Reviews and accepts conclusions; provides accurate declarations |
| Formal assessment and certification | C (with assessor) | Readiness support only; no certification | Engages QSA/QPA/ASV/lab as the standard requires |
| Remediation of findings | C | Recommendations and tracking only; never changes customer systems | Implements and evidences remediation |
| Data retention settings | S | Enforces defaults and configured policy | Chooses retention within allowed limits |
| Offboarding | S | Export, crypto-shred, deletion attestation | Requests offboarding; retrieves export |
| Sub-processors (model provider, etc.) | P | Maintains register; notifies changes | Reviews register; objects per contract |
| Incident notification | S | Notifies tenant of incidents affecting its data | Notifies platform of suspected compromise of its accounts |
| Platform's PCI DSS / TPSP status | P | Completes and shares scope assessment and relevant attestations when available | Includes platform in its TPSP management (PCI DSS 12.8 process, per its own assessor) |
