# ADR-0008 — Pool tenancy with row-level security and per-tenant KMS keys

| Status | Proposed · rev 2 · 2026-11-30 (AR-01, AR-06, AR-07, AR-21 applied) |
|---|---|
| Sources | P09-S47, P03-S08, A-05, M-05, R-07 |

**Decision.**
1. Shared tables with `tenant_id` on every tenant-owned row. Only **Core** (and the Evidence service through Core APIs) sets tenant context: `SET LOCAL app.tenant_id` inside each transaction, from the authenticated principal. **FORCE RLS** on all tenant tables; policies fail closed when the setting is absent. No other unit has credentials to these tables (ADR-0021). Connection pooling uses transaction mode with `SET LOCAL` only, so context never leaks between transactions.
2. **Keys:** one KMS **multi-region** customer-managed key per tenant, with a replica only in the tenant's DR region inside its residency geography (ADR-0024). Used for evidence objects (SSE-KMS), per-tenant data keys (checkpoints, LLM trace store, connector secrets, encrypted content columns).
3. **Encrypted columns:** free-text tenant content not needed for search (chat transcripts, interview records, reviewer comments, connector metadata) is envelope-encrypted with the tenant data key. Searchable content (evidence chunks, FTS vectors, embeddings, architecture model) is plaintext in the tenant's partition, protected by RLS and storage encryption.
4. **Deletion** (FR-TEN-05): logical deletion of all tenant rows and partitions + crypto-shred of the tenant key (primary and replica) + expiry of backups and snapshots within the backup retention window (≤ 35 days). The deletion attestation states this exact sequence and the date by which no copy remains (ADR-0024).
5. **Caches:** no shared application cache at launch. Any future cache must use tenant-prefixed keys and an ADR.
6. Silo (dedicated account/DB) remains a future offering through the same IaC.

**Alternatives.** Schema per tenant; DB per tenant (cost); full column encryption of searchable text (breaks FTS and vector search).
**Security.** App authorization + Core-only tenant context + FORCE RLS; isolation suite is a release gate.
**Compliance.** Honest deletion claim (AR-06).
**Cost.** Multi-region key per tenant ≈ 2 keys/tenant (verify pricing).
**Requirement impact.** FR-TEN-03, FR-TEN-05, FR-IAM-04, NFR-SEC-01/03, NFR-PRV-04.

**Rev 3 · 2026-11-30 (SR-15).** Correction: RDS/Aurora storage, snapshots and PITR are encrypted with a **cell database key** (one per instance), not tenant keys. Tenant crypto-shred covers S3 objects, connector secrets, encrypted columns, checkpoints and LLM traces; database rows, chunks and embeddings in backups are removed only by **backup expiry** (≤ 35 days). The evidence bucket is versioned (required for replication); purges delete **all object versions in both regions**. A DLP-miss runbook records any prohibited data that may persist in backups in a register with its expiry date. The evidence-chunk tables may use a separate database with shorter PITR (decision at Phase 1).
