# ADR-0026 — Per-tenant quotas, rate limits and fair sharing

| Status | Proposed · 2026-11-30 (resolves AR-21) |
|---|---|
| Sources | P09-S47, P05-S27, P12-S61, NFR-SCL-04/05 |

**Decision.**
1. **Counter store:** PostgreSQL (Core) — token buckets and quota counters as rows updated atomically, with short leases for in-flight work. No Redis/ElastiCache at launch; revisit if counter contention appears in load tests.
2. **API rate limits:** WAF rate rules per IP (coarse) + Core per-tenant and per-user limits (fine).
3. **AI fairness:** per-tenant concurrency semaphores for graph runs and gateway calls; the gateway allocates the account-level Bedrock tokens-per-minute quota by weighted fair share across active tenants. Large fan-outs (e.g. applicability over 3,000 requirements) are paced within the tenant's share.
4. **Queues:** AI and ingestion work queues are SQS FIFO with **message group id = tenant**, so one tenant's backlog cannot block others; within a tenant, ordering per assessment is kept by the consumer. **Changed for ingestion 2026-12-25 (ADR-0010 amendment 8):** standard queues; the parse and DLP messages carry the tenant as message group, and the scan queue, fed by S3, has no per-tenant fairness.
5. **Bedrock quota planning:** requested from CAP-04 × fan-out at Step 7.
**Requirement impact.** FR-TEN-04, NFR-SCL-04/05.
