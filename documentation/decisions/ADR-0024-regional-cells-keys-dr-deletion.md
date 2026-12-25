# ADR-0024 — Regional cells, tenant keys, disaster recovery and honest deletion

| Status | Proposed · 2026-11-30 (resolves AR-06, AR-07, AR-30) |
|---|---|
| Sources | P09-S47, P09-S49, P15-S69 #22, M-01, M-05, B-03 |

**Decision.**
1. **Regional cells.** The deployable unit is a **cell**: the complete stack in one region. A small **global tenant directory** (tenant id → home cell, residency geography; no customer content) routes users. Launch with one cell; residency is enforced by placing a tenant in a cell inside its geography.
2. **Model geography.** Tenant model policy lists an allowed **geography** and the permitted Bedrock inference-profile types: in-region, geographic cross-region (same geography), global. **Global is denied by default.** B-03 must confirm that the required Claude models are available within each launch geography before HLD sign-off.
3. **Keys.** Per-tenant KMS multi-region keys with one replica in the cell's DR region (same geography). Crypto-shred schedules deletion of primary and replica.
4. **DR targets (proposals).**

| Failure | Mechanism | RTO | RPO |
|---|---|---|---|
| AZ / component | Multi-AZ RDS/Aurora, EKS across 3 AZs | 1 h | ≤ 15 min (PITR); near zero for Multi-AZ |
| Region loss | Cross-region snapshot copy hourly + S3 cross-region replication (evidence bucket only) under replica keys; IaC rebuild | 12 h | 1 h (≤ 1 min if Aurora Global Database is chosen at Step 7, HLD-O7) |

5. **Identity DR.** Federated users are unaffected after the pool is rebuilt and IdPs re-registered from configuration in IaC. Local users must reset passwords and re-enrol MFA (Cognito cannot export password hashes); this is stated in the customer DR runbook.
6. **Deletion attestation** states the actual sequence: (a) logical deletion of all rows and partitions; (b) crypto-shred of the tenant keys (primary and replica) after the 7-day minimum KMS waiting period; (c) expiry of snapshots and backups within 35 days; (d) audit metadata retained per ADR-0017. The attestation gives the date by which no copy remains.
7. **DR drill** (restore into the DR region using replica keys) is a **Phase 1 exit criterion**, because key and backup design is fixed in Phase 1.

**Alternatives.** Single-region keys with re-encryption on copy (more moving parts); active-active multi-region (post-GA).
**Cost.** Replica keys, snapshot copies, replication; Aurora Global optional.
**Requirement impact.** FR-TEN-02, FR-TEN-05, NFR-AVL-03/04/05, NFR-PRV-01/04.

**Rev 2 · 2026-11-30 (SR-15).** DB snapshot copies to the DR region use the cell's DR database key (not per-tenant replica keys). The deletion attestation therefore states: tenant-key crypto-shred for objects, secrets, encrypted columns, checkpoints and traces; database backup expiry within 35 days for everything else.

**Rev 3 · 2026-12-22 (D-21, B-03).** Customers are expected in Europe, the USA, India and the Middle East. The first cell is in Europe. What each geography needs, from AWS pages read on 2026-12-22 (`../planning/PHASE1_DECISION_BRIEF.md`):

| Geography | Fits this design | Before a cell can be built there |
|---|---|---|
| Europe (first) | Yes | The regions below |
| USA | Yes | Nothing in the design |
| India | No | It has two AWS regions, and D-19 needs a third for the audit anchors: an ADR-0017 amendment with a security review. Legal advice on payment-data storage |
| Middle East | No | Bedrock lists no Claude profile that stays in the geography, only global routing, which decision 2 denies by default. The regions are also in different countries (UAE, Bahrain, Israel), so country-level residency leaves no in-country DR region |

*Proposed, not decided:* primary `eu-central-1` (Frankfurt), DR `eu-west-1` (Ireland), third region for the audit anchors `eu-north-1` (Stockholm). All three are in the EU and list EU profiles for Claude Opus 5.5 and Sonnet 5.5. Confirm the profile's destination regions, service availability, quotas and prices first.

**Middle East customers.** Until a cell exists there, a tenant can be placed in the European cell only if its contract and local law allow hosting outside its country. That is a legal question for each customer, not a technical default. No tenant is moved to global inference to work around it.

**Rev 4 · 2026-12-24 (evidence storage module). Open: how evidence reaches the DR region.** S3 cross-region replication
under replica keys, as decided above, cannot be built as designed:
- The tenant-key policies and the guard SCP let only Core and the DLP stage use tenant keys. A replication role would be refused.
- S3 can pick the matching replica key by itself, but the documentation of our pinned AWS provider (6.75.0) does not
  offer that setting. AWS does not document whether the copy keeps the `tenant` and `purpose` encryption context,
  which the key policies need.

`modules/s3-evidence` therefore sets up no replication, and NFR-AVL-05 is not met across regions. Two ways out, to be
decided before the gate 22 drill:

| Option | For | Against |
|---|---|---|
| A replication role | S3 does the copying and reports its delay | One role could decrypt every tenant's evidence. Key policies, SCP and both linters change. Context behaviour must be proven first |
| **The DLP stage writes a second copy** (recommended) | The replica-key policy already allows it, and no role gains access to evidence | We build the retries, the backlog alarm (instead of D-06) and the deletion of both copies |
