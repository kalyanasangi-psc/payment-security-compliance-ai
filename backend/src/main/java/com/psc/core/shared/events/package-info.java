/**
 * Domain-event delivery (ADR-0002): the outbox relay, the publisher port and its local PostgreSQL
 * queue adapter, and the idempotent-consumer dispatcher. Events carry identifiers only.
 */
package com.psc.core.shared.events;
