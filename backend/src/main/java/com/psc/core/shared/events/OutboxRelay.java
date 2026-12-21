package com.psc.core.shared.events;

import com.psc.core.shared.events.persistence.EventStore;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The outbox relay (ADR-0002 rev 2). One run claims unrelayed events in a short transaction (each
 * event leased, so concurrent relays claim disjoint events), publishes them with no transaction or
 * connection held, then marks the confirmed ones relayed. A relay that stops between publishing and
 * marking leaves its events leased; after the lease they are published again, which the queue's
 * message id and the consumers' idempotency ledger absorb (at least once, never a lost event).
 */
@Component
public class OutboxRelay {

  private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);

  static final int BATCH = 100;

  /** Runs per scheduled sweep at most, so a backlog drains without holding the thread for ever. */
  static final int MAX_RUNS = 20;

  private final EventStore store;
  private final EventPublisher publisher;
  private final TransactionTemplate transaction;
  private final int leaseSeconds;

  OutboxRelay(
      EventStore store,
      EventPublisher publisher,
      PlatformTransactionManager transactionManager,
      @Value("${psc.events.relay-lease-seconds:30}") int leaseSeconds) {
    if (leaseSeconds < 5 || leaseSeconds > 300) {
      throw new IllegalStateException("psc.events.relay-lease-seconds must be 5-300");
    }
    this.store = store;
    this.publisher = publisher;
    this.leaseSeconds = leaseSeconds;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      fixedDelayString = "${psc.events.relay-interval:PT1S}",
      initialDelayString = "${psc.events.relay-interval:PT1S}")
  public void sweep() {
    for (int i = 0; i < MAX_RUNS && relayOnce() == BATCH; i++) {
      // a full batch: more may be waiting. A failure ends the sweep (logged by the scheduler's
      // error handler, class only); the claimed events stay leased and are retried.
    }
  }

  /** Claims, publishes and marks one batch; returns the number of events claimed. */
  public int relayOnce() {
    List<OutboxRecord> claimed = claim();
    if (claimed.isEmpty()) {
      return 0;
    }
    publishAndMark(claimed);
    return claimed.size();
  }

  /** The claim step alone, in its own transaction (fault injection: publish without a mark). */
  public List<OutboxRecord> claim() {
    List<OutboxRecord> claimed = transaction.execute(status -> store.claim(BATCH, leaseSeconds));
    return claimed == null ? List.of() : claimed;
  }

  /** Publishes the claimed events outside any transaction and marks the confirmed ones relayed. */
  public void publishAndMark(List<OutboxRecord> claimed) {
    List<UUID> confirmed = publish(claimed);
    if (!confirmed.isEmpty()) {
      transaction.execute(status -> store.mark(confirmed));
    }
  }

  /**
   * Publishes outside any transaction; returns the confirmed ids in claim order. A transport
   * failure propagates: nothing is marked, and the events are published again after their lease.
   */
  public List<UUID> publish(List<OutboxRecord> claimed) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("events are published only outside a transaction");
    }
    boolean done = false;
    try {
      Set<UUID> confirmed = publisher.publish(claimed);
      done = true;
      return claimed.stream().map(OutboxRecord::eventId).filter(confirmed::contains).toList();
    } finally {
      if (!done) {
        LOG.warn("Publishing {} outbox events failed; retried after their lease", claimed.size());
      }
    }
  }
}
