package com.psc.core.shared.events;

import com.psc.core.shared.events.persistence.EventStore;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The local transport (ADR-0002 local implementation): each event is put on the queue of every
 * consumer subscribed to its type, in one transaction. The queue rows are copied from the outbox
 * rows by the database, so only event ids cross this call. An event no consumer subscribes to is
 * confirmed without a message. Until the SQS adapter exists, {@code psc.events.transport} must be
 * {@code local}; Core refuses to start otherwise.
 */
@Component
public class LocalQueuePublisher implements EventPublisher {

  private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_.-]{0,62}");

  private final EventStore store;
  private final List<EventConsumer> consumers;
  private final TransactionTemplate transaction;

  LocalQueuePublisher(
      EventStore store,
      List<EventConsumer> consumers,
      PlatformTransactionManager transactionManager,
      @Value("${psc.events.transport:local}") String transport) {
    if (!"local".equals(transport)) {
      throw new IllegalStateException(
          "psc.events.transport must be 'local' until the SQS adapter exists");
    }
    validate(consumers);
    this.store = store;
    this.consumers = List.copyOf(consumers);
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Consumer names are queue and ledger names: well formed and unique; types non-empty. */
  static void validate(List<EventConsumer> consumers) {
    Set<String> names = new HashSet<>();
    for (EventConsumer consumer : consumers) {
      String name = consumer.name();
      if (name == null || !NAME.matcher(name).matches() || !names.add(name)) {
        throw new IllegalStateException("invalid or duplicate event consumer name: " + name);
      }
      if (consumer.eventTypes() == null || consumer.eventTypes().isEmpty()) {
        throw new IllegalStateException("event consumer " + name + " subscribes to no event type");
      }
    }
  }

  @Override
  public Set<UUID> publish(List<OutboxRecord> events) {
    if (events.isEmpty()) {
      return Set.of();
    }
    transaction.executeWithoutResult(status -> {
      for (EventConsumer consumer : consumers) {
        List<UUID> ids =
            events.stream()
                .filter(e -> consumer.eventTypes().contains(e.eventType()))
                .map(OutboxRecord::eventId)
                .toList();
        if (!ids.isEmpty()) {
          store.enqueue(consumer.name(), ids);
        }
      }
    });
    Set<UUID> confirmed = new HashSet<>();
    events.forEach(e -> confirmed.add(e.eventId()));
    return confirmed;
  }
}
