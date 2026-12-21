package com.psc.core.shared.events;

import com.psc.core.shared.events.persistence.EventLedger;
import com.psc.core.shared.events.persistence.EventQueueStore;
import com.psc.core.shared.events.persistence.ReceivedMessage;
import com.psc.core.shared.security.SystemContext;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Delivers queued domain events to their consumers (ADR-0002), each on a schedule of its own so a
 * failing consumer never delays another. For each message received (leased, with a receipt):
 *
 * <ol>
 *   <li>the envelope is checked against the queued row: schema version, event id, tenant and type
 *       (the consumer must subscribe to it). A mismatch dead-letters the message, audited in the
 *       row's tenant; the handler never runs;
 *   <li>the handler runs bound to the row's tenant (the system binding reads it again for the held
 *       receipt; a tenant that is not active is never bound), in one transaction with the
 *       consumer's ledger entry: an event already in the ledger is not handled again;
 *   <li>the message is deleted. A handler failure rolls back and the message is released with
 *       backoff (2, 4, 8, 16 s); the queue dead-letters it at its sixth receive.
 * </ol>
 */
@Component
public class EventDispatcher implements SmartInitializingSingleton, DisposableBean {

  private static final Logger LOG = LoggerFactory.getLogger(EventDispatcher.class);

  static final int BATCH = 20;
  static final int VISIBILITY_SECONDS = 30;
  private static final int MAX_FIELD = 128;

  private final EventQueueStore store;
  private final EventLedger ledger;
  private final SystemContext system;
  private final JsonMapper json;
  private final Map<String, EventConsumer> consumers;
  private final TransactionTemplate transaction;
  private final TaskScheduler scheduler;
  private final Duration interval;
  private final List<ScheduledFuture<?>> scheduled = new ArrayList<>();

  EventDispatcher(
      EventQueueStore store,
      EventLedger ledger,
      SystemContext system,
      JsonMapper json,
      List<EventConsumer> consumers,
      PlatformTransactionManager transactionManager,
      @Qualifier(EventScheduler.NAME) TaskScheduler scheduler,
      @Value("${psc.events.dispatch-interval:PT1S}") Duration interval) {
    LocalQueuePublisher.validate(consumers);
    if (interval == null || interval.isNegative() || interval.isZero()) {
      throw new IllegalStateException("psc.events.dispatch-interval must be positive");
    }
    this.store = store;
    this.ledger = ledger;
    this.system = system;
    this.json = json;
    this.consumers =
        consumers.stream()
            .collect(Collectors.toUnmodifiableMap(EventConsumer::name, Function.identity()));
    this.scheduler = scheduler;
    this.interval = interval;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Override
  public void afterSingletonsInstantiated() {
    for (EventConsumer consumer : consumers.values()) {
      scheduled.add(
          scheduler.scheduleWithFixedDelay(
              () -> dispatchOnce(consumer.name()), Instant.now().plus(interval), interval));
    }
  }

  @Override
  public void destroy() {
    scheduled.forEach(f -> f.cancel(false));
  }

  /**
   * Receives and processes one batch of the consumer's queue; returns the messages received. A
   * handler failure propagates after its message (and the rest of the batch) is released.
   */
  public int dispatchOnce(String consumerName) {
    EventConsumer consumer = consumers.get(consumerName);
    if (consumer == null) {
      throw new IllegalArgumentException("unknown event consumer");
    }
    List<ReceivedMessage> messages = store.receive(consumer.name(), BATCH, VISIBILITY_SECONDS);
    if (messages == null || messages.isEmpty()) {
      return 0;
    }
    int next = 0;
    try {
      for (; next < messages.size(); next++) {
        process(consumer, messages.get(next));
      }
    } finally {
      // Not reached because an earlier handler failed: visible again at once, and this receive is
      // not counted, so a message behind a poison one is never dead-lettered unhandled.
      if (next + 1 < messages.size()) {
        List<ReceivedMessage> tail = List.copyOf(messages.subList(next + 1, messages.size()));
        store.returnUnhandled(consumer.name(), tail);
      }
    }
    return messages.size();
  }

  private void process(EventConsumer consumer, ReceivedMessage message) {
    Optional<EventEnvelope> envelope = envelope(consumer, message);
    if (envelope.isEmpty()) {
      store.deadLetterInvalid(consumer.name(), message);
      LOG.warn(
          "Event {} on queue {} dead-lettered: envelope does not match its row",
          message.messageId(),
          consumer.name());
      return;
    }
    EventEnvelope event = envelope.get();
    boolean committed = false;
    try {
      Optional<Boolean> held =
          system.forEventMessage(
              consumer.name(),
              message.messageId(),
              message.receipt(),
              () -> transaction.execute(status -> apply(consumer, message, event)));
      committed = true;
      if (held.isPresent()) {
        store.delete(consumer.name(), message);
      }
    } finally {
      if (!committed) {
        int delay = backoffSeconds(message.receiveCount());
        store.release(consumer.name(), message, delay);
        LOG.warn(
            "Consumer {} failed on event {} (receive {}); retried in {} s",
            consumer.name(),
            message.messageId(),
            message.receiveCount(),
            delay);
      }
    }
  }

  /** The ledger entry and the effect, in one transaction bound to the row's tenant. */
  private Boolean apply(EventConsumer consumer, ReceivedMessage message, EventEnvelope event) {
    UUID bound = TenantContextHolder.require().tenantId();
    if (!bound.equals(event.tenantId())) {
      throw new IllegalStateException("event tenant does not match the bound tenant");
    }
    if (ledger.recordConsumed(consumer.name(), message)) {
      consumer.handle(event);
    }
    return Boolean.TRUE;
  }

  static int backoffSeconds(int receiveCount) {
    return 1 << Math.min(Math.max(receiveCount, 1), 4);
  }

  /** The envelope, when it matches the queued row and the consumer's subscription. */
  Optional<EventEnvelope> envelope(EventConsumer consumer, ReceivedMessage message) {
    try {
      JsonNode root = json.readTree(message.envelope());
      if (!"1.0".equals(text(root, "schemaVersion"))
          || !message.messageId().toString().equals(text(root, "eventId"))
          || !message.tenantId().toString().equals(text(root, "tenantId"))
          || !message.eventType().equals(text(root, "eventType"))
          || !consumer.eventTypes().contains(message.eventType())) {
        return Optional.empty();
      }
      JsonNode subject = root.path("subject");
      String kind = text(subject, "kind");
      String id = text(subject, "id");
      if (kind == null || id == null) {
        return Optional.empty();
      }
      List<String> related = new ArrayList<>();
      JsonNode relatedNode = root.path("relatedIds");
      if (!relatedNode.isMissingNode()) {
        if (!relatedNode.isArray() || relatedNode.size() > 100) {
          return Optional.empty();
        }
        for (JsonNode r : relatedNode) {
          if (!r.isString() || r.asString().length() > MAX_FIELD) {
            return Optional.empty();
          }
          related.add(r.asString());
        }
      }
      String occurred = text(root, "occurredAt");
      if (occurred == null) {
        return Optional.empty();
      }
      return Optional.of(
          new EventEnvelope(
              message.messageId(),
              message.eventType(),
              message.tenantId(),
              Instant.parse(occurred),
              kind,
              id,
              related,
              text(root, "correlationId")));
    } catch (JacksonException | DateTimeParseException e) {
      return Optional.empty();
    }
  }

  /** A bounded string field, or null when missing, not a string or too long. */
  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (!value.isString() || value.asString().length() > MAX_FIELD) {
      return null;
    }
    return value.asString();
  }
}
