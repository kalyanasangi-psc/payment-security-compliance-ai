package com.psc.core.shared.events;

import java.util.Set;

/**
 * An idempotent consumer of domain events (ADR-0002: delivery is at least once). Each consumer has
 * its own queue, named after it. {@link #handle} runs in a transaction bound to the event's tenant
 * (taken from the queued row, never from the envelope alone), together with the consumer's entry in
 * the idempotency ledger: an event whose entry already exists is not handled again. A handler that
 * throws rolls back; the event is retried with backoff and dead-lettered after 5 receives.
 *
 * <p>An event is a notification, not proof (security review L3): code of the event's own tenant can
 * write an outbox row, so a handler re-reads the subject's state under RLS and never trusts the
 * envelope's ids or claims as facts.
 */
public interface EventConsumer {

  /** The queue and ledger name: lower case, {@code [a-z][a-z0-9_.-]{0,62}}, unique. */
  String name();

  /** The event types this consumer subscribes to (non-empty). */
  Set<String> eventTypes();

  /** Applies the event's effect in the bound tenant, inside the caller's transaction. */
  void handle(EventEnvelope event);
}
