# ADR-0002 — SQS messaging with transactional outbox

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P03-S11, P05-S27, P11-S58, P08-S43 |

**Context.** Evidence collection, AI workflows, testing jobs and continuous-compliance events are asynchronous and must be idempotent, with dead-letter handling.

**Decision.** AWS SQS (standard queues; FIFO where ordering or deduplication per key matters, e.g. per-assessment events). The Core backend writes domain events to an **outbox table** in the same transaction as the state change; a relay publishes to SQS. Every message carries tenant id (from server context), idempotency key, correlation id and schema version. Each queue has a DLQ with alarms (NFR-OBS-06).

**Alternatives.** EventBridge as primary bus (kept for AWS-native triggers in Phase 7); Kafka/MSK (rejected: operational cost not justified at CAP-04 volumes).

**Security.** Separate queues per trust boundary; the testing job queue is the only path into the worker account (ADR-0012), with queue policy restricting senders. Messages carry IDs, not evidence content.
**Compliance.** Outbox guarantees no state change without its event → no silent loss of reassessment triggers.
**Cost.** Low, pay per request.
**Scalability.** SQS scales without capacity planning.
**Requirement impact.** P05-S27 (idempotency, DLQ, duplicate prevention), P11-S58 (event model).
**Consequences.** Consumers must be idempotent; ordering only where FIFO is used.

**Rev 2 · 2026-11-30 (review Q4, AR-19, AR-21).** The outbox relay runs as one active instance per outbox partition, elected with a PostgreSQL advisory lock; failover occurs when the lock holder stops. Delivery is at-least-once; consumers are idempotent. Domain events are consumed by **Core** (which decides whether to start or resume graph runs) and by the Evidence service; the AI service does not consume domain events directly. AI and ingestion work queues are FIFO with message group = tenant (ADR-0026).
