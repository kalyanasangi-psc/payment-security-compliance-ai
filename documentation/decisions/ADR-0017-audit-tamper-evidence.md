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
