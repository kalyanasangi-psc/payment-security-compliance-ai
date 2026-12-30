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

## Amendment 1 — Live use counted under a lock (approved 2026-12-29)

| Status | **Approved** 2026-12-29 by the product owner with the plan for M5 |
|---|---|

1. **Change to §1.** For AI cost, AI runs, stored evidence and open assessments nothing is reserved and given back. The transaction that creates something locks the company's row in `quota_counter`, counts what is really there, and creates it. Two requests at the last free place wait for each other, and a crashed AI run leaves nothing behind that would have to be returned. A running AI run counts with the most its current segment may still spend. One that was cancelled or failed counts with one model call for five minutes, because its last call may still be reported. An announced upload counts for the 30 minutes in which its file may arrive, and one person has at most 20 of them. Requests per minute are a counter changed in one statement.
2. **Limits** are settings of the installation, equal for all companies until M9: AI $25 a month, 3 AI runs at a time, 10 GB of evidence, 50 open assessments, 600 requests a minute per person and 3,000 per company. The shared limit of $50 for the real model stays on top.
3. **A limit only stops something new** (429, audited after the request, so that a refusal never waits for a second database connection; a notice at 80% and 100%). Reading, reviewing and reports always work. Continuing an AI run that is waiting counts as new.
4. Fair sharing of the model's capacity (§3) and queues follow with AWS.

## Amendment 2 — Limits per plan, and plans without payments (approved 2026-12-30)

| Status | **Approved** 2026-12-30 by the product owner with the plan for M9 |
|---|---|

1. **Change to amendment 1, §2.** A company with a plan has the limits of its plan. A company without one keeps the limits of the installation, so nothing changed for existing companies.
2. **Plans** have versions that never change, with limits, a price and a price for each booked standard, in whole cents. Both existing plans and their prices are invented. Two platform operators assign one; a company gets at most one trial.
3. **An ended plan or a smaller limit stops only something new**: assessments, versions, AI runs, connections and test plans (403 `PLAN_ENDED`). Reading, reviewing, evidence, finishing open assessments and reports go on. Nothing is deleted and no result changes.
4. **A booked standard** is an entitlement. Taking it away stops new assessments only.
5. **Monthly statement.** Each day belongs to the plan given last on it. A line costs the monthly price times its days divided by the days of the month, rounded half up once. A trial costs nothing. A month is closed a day after its end, once, with its checksum, and never changes. It says that it is not an invoice.
6. No payment provider and no card data. Operators use the admin listener; there are no web pages for them.
