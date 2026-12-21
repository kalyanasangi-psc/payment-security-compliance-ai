package com.psc.core.shared.events;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Publishes claimed outbox events to the transport (ADR-0002): the local PostgreSQL queue now, SQS
 * in the AWS increment. Called outside any transaction. Delivery is at least once: an event whose
 * publication is not confirmed is published again after its relay lease, so consumers must be
 * idempotent ({@link EventConsumer}).
 */
public interface EventPublisher {

  /**
   * Publishes the events and returns the ids the transport confirmed; the others are retried.
   *
   * @throws RuntimeException when the transport fails; nothing is confirmed then
   */
  Set<UUID> publish(List<OutboxRecord> events);
}
