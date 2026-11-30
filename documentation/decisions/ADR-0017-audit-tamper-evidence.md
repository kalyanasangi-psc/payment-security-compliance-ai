# ADR-0017 — Tamper-evident audit: Merkle batches anchored to Object Lock

| Status | Proposed · rev 2 · 2026-11-30 (AR-28 applied) |
|---|---|
| Sources | P04-S21, P12-S62, M-15, M-05 |

**Decision.**
1. Audit events are inserted freely (no per-row chaining, so no write serialisation). Application roles have INSERT only; UPDATE/DELETE are revoked and blocked by trigger.
2. Every **5 minutes** a batcher computes a Merkle root per tenant over new events, chains it to the tenant's previous root, and writes it to an **S3 Object Lock (compliance mode)** bucket in the **log-archive account**. A **platform chain** covers platform-level events (pack publication, admin actions, support access, key operations).
3. Migrations and owner-role sessions run only through a break-glass procedure that raises an alert; any change between anchors is detected at the next verification.
4. A verifier recomputes roots daily and alerts on mismatch.
5. **Tenant deletion:** audit records are reduced to non-content metadata (actor id, event type, object ids and hashes, timestamps), retained 7 years on the legal basis of record-keeping, and this is stated in the deletion attestation.
6. Non-production uses Object Lock **governance mode** with short retention to avoid long-lived cost.
**Alternatives.** Per-row hash chain (write bottleneck); QLDB (end of support — verify).
**Requirement impact.** FR-PROV-04, NFR-SEC-06/07.
**Consequences.** Time source: AWS Time Sync; UTC.

**Rev 3 · 2026-11-30 (SR-16).** (1) Batches are cut at a **snapshot horizon** (the oldest in-progress transaction at batch time), so late-committing rows are anchored in the next batch. (2) Leaves are **salted per-field commitments**; content fields can be removed at tenant deletion without changing leaf hashes. (3) Anchors use deterministic keys with conditional writes (`If-None-Match: *`) in the Object Lock bucket. (4) The **verifier runs in the log-archive account** against a read-only replica. (5) Leaves also include hashes of `requirement_status` history rows, `approval` rows and issued-report digests. (6) **pgaudit** logs owner/break-glass sessions to Firehose → Object Lock storage. (7) SCP denies deletion of security log groups and retention reductions. Residual: an insider with owner rights can still fabricate events within one 5-minute window; break-glass alerts and pgaudit make this detectable.
