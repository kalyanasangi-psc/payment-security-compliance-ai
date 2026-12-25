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

**Local implementation · 2026-12-21 (plan approved by the product owner 2026-12-20; V21).** Until the AWS account exists, the relay publishes through an `EventPublisher` interface whose only adapter is a PostgreSQL queue (`event_message`). The SQS adapter is added behind the same interface in the AWS increment; `psc.events.transport` accepts only `local` until then.
- **Relay** (`OutboxRelay`): claims unrelayed events in a short transaction (a 30-second lease per event, `SKIP LOCKED`, so concurrent relays claim disjoint events), publishes with no transaction held, then marks the confirmed ones relayed. Only events under a live lease are enqueued or marked. A relay that stops between publishing and marking publishes the events again after the lease.
- **Deviation from rev 2 (security review L2):** no advisory-lock leader. Any database session can hold an advisory lock and would starve the relay without a trace; the per-event lease gives the same exclusion. Ordering across relays is not guaranteed; consumers must not rely on it (FIFO groups come with SQS).
- **Queue semantics match SQS:** the message id is the event id, so a re-publish of a message still queued is a no-op. Each receive sets a visibility lease with a fresh receipt, and delete or release needs that receipt. The receive count is kept, and a message is dead-lettered (`max_receives_exceeded`, audited in its tenant) at its sixth receive. Queue rows are copied from the outbox row by the database; a caller names event ids only.
- **Consumers** (`EventConsumer`, one queue each): the dispatcher checks the envelope against the queued row (schema version, event id, tenant, subscribed type). A mismatch is dead-lettered as `invalid_envelope` and audited. Otherwise the handler runs bound to the row's tenant, through the system binding (ADR-0010 amendment 2 pattern), in one transaction with the consumer's idempotency-ledger entry (`consumed_event`, written only by `record_consumed_event` for a held message of the bound tenant), so a redelivered event is not applied twice. A failure is retried after 2, 4, 8 and 16 seconds; the rest of its batch is returned uncounted. A tenant that is not active is never received or bound: its messages wait. Handlers treat an event as a notification and re-read the subject under RLS.
- **Retention:** relayed outbox rows, ledger rows and dead messages are purged after 90 days (R-OPS).
- **Relay role (V22, 2026-12-21):** the relay and queue definers run only as `psc_events`, which Core reaches through its own small pool (`EventsDatabase`; required password, checked at start-up outside local/test; session limits; no idle connections; never inside another transaction). `psc_app` keeps only `record_consumed_event`, the consumers' ledger entry in the tenant transaction of the effect. This closes the review's M2 remainder (THREAT_MODEL TM-63 residual now L). Event purges run as `psc_events` too (`EventHousekeeping`).
- **Backlog metrics (V23, 2026-12-21):** `event_backlog()` (psc_events only, aggregates without identifiers) feeds gauges for the unrelayed outbox, and per queue the ready and dead messages, each as a count and the age of the oldest, plus a heartbeat (`EventBacklogMetrics`, every 30 s on the event scheduler). Alarms D-08, D-11 and D-12 in `operations/ALARMS.md`; not exported until a metrics exporter exists (ALARMS G-05).
- **No production consumer exists yet.** Notifications and reassessment triggers will be consumers when they are built. Gate 21's outbox cases use a test consumer (`OutboxRecoveryGateTest`).

**Ingestion queues · 2026-12-25 (ADR-0010 amendment 8).** The three queues of the evidence pipeline are standard queues, not FIFO as rev 2 says. AI work queues are not built; rev 2 stands for them until they are.
