package com.psc.core.shared.events;

import com.psc.core.shared.events.persistence.EventQueueStore;
import com.psc.core.shared.events.persistence.EventQueueStore.BacklogRow;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Backlog gauges for the outbox relay and the local queue (V23; operations/ALARMS.md D-08, D-11 and
 * D-12): read as {@code psc_events} on the event scheduler, aggregates only (no identifiers, no
 * tenant).
 *
 * <ul>
 *   <li>{@value #OUTBOX_ITEMS} and {@value #OUTBOX_AGE}: unrelayed outbox events and the age of the
 *       oldest (a stalled relay).
 *   <li>{@value #READY_ITEMS} and {@value #READY_AGE}, tagged {@code queue}: messages ready for
 *       delivery, of active tenants, and the time the oldest has been ready (a stalled consumer).
 *   <li>{@value #DEAD_ITEMS} and {@value #DEAD_AGE}, tagged {@code queue}: dead-lettered messages.
 *   <li>{@value #LAST_SUCCESS}: epoch second of the last successful read (heartbeat; NaN before the
 *       first). A failed read keeps the previous values and does not move it, so a heartbeat alarm
 *       sees the failure; the exception goes to the scheduler's error handler.
 * </ul>
 *
 * A queue's gauges are registered when it first appears and then read 0 while it is empty. Queue
 * names are code-defined (V21 checks their form); at most {@value #MAX_QUEUES} are tagged.
 */
@Component
public class EventBacklogMetrics {

  static final String OUTBOX_ITEMS = "psc.events.outbox.unrelayed";
  static final String OUTBOX_AGE = "psc.events.outbox.oldest_age";
  static final String READY_ITEMS = "psc.events.queue.ready";
  static final String READY_AGE = "psc.events.queue.ready_oldest_age";
  static final String DEAD_ITEMS = "psc.events.queue.dead";
  static final String DEAD_AGE = "psc.events.queue.dead_oldest_age";
  static final String LAST_SUCCESS = "psc.events.backlog.last_success";
  static final int MAX_QUEUES = 32;

  private static final Logger LOG = LoggerFactory.getLogger(EventBacklogMetrics.class);

  /** Count and oldest age of one aggregate, read and replaced as one (review of V23, I2). */
  private record Snapshot(double items, double age) {}

  /** One aggregate; the gauges read its current snapshot. */
  private static final class Value {
    private final AtomicReference<Snapshot> now = new AtomicReference<>(new Snapshot(0, 0));

    void set(long count, double oldest) {
      now.set(new Snapshot(count, oldest));
    }

    double items() {
      return now.get().items();
    }

    double age() {
      return now.get().age();
    }
  }

  private final EventQueueStore store;
  private final MeterRegistry meters;
  private final Clock clock;
  private final Value outbox = new Value();
  private final Map<String, Value> ready = new ConcurrentHashMap<>();
  private final Map<String, Value> dead = new ConcurrentHashMap<>();
  private final AtomicLong lastSuccess = new AtomicLong();
  private final AtomicBoolean overflowLogged = new AtomicBoolean();

  @Autowired
  EventBacklogMetrics(EventQueueStore store, MeterRegistry meters) {
    this(store, meters, Clock.systemUTC());
  }

  EventBacklogMetrics(EventQueueStore store, MeterRegistry meters, Clock clock) {
    this.store = store;
    this.meters = meters;
    this.clock = clock;
    Gauge.builder(OUTBOX_ITEMS, outbox, Value::items)
        .description("Outbox events not yet relayed")
        .baseUnit("events")
        .register(meters);
    Gauge.builder(OUTBOX_AGE, outbox, Value::age)
        .description("Age of the oldest outbox event not yet relayed")
        .baseUnit("seconds")
        .register(meters);
    // NaN (no data) until the first successful read, so a new pod is not reported as stale since
    // 1970 (review of V23, L4); missing data is breaching for the heartbeat alarm.
    Gauge.builder(LAST_SUCCESS, lastSuccess, v -> v.get() == 0 ? Double.NaN : v.get())
        .description("Epoch second of the last successful event backlog read")
        .baseUnit("seconds")
        .register(meters);
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      fixedDelayString = "${psc.events.metrics-interval:PT30S}",
      initialDelayString = "${psc.events.metrics-interval:PT30S}")
  public void refresh() {
    Set<String> seenReady = new HashSet<>();
    Set<String> seenDead = new HashSet<>();
    for (BacklogRow row : store.backlog()) {
      switch (row.kind()) {
        case "outbox" -> outbox.set(row.items(), row.oldestAgeSeconds());
        case "ready" -> {
          if (queue(ready, READY_ITEMS, READY_AGE, row)) {
            seenReady.add(row.queue());
          }
        }
        case "dead" -> {
          if (queue(dead, DEAD_ITEMS, DEAD_AGE, row)) {
            seenDead.add(row.queue());
          }
        }
        default -> {
          // A kind this version does not know: ignored.
        }
      }
    }
    ready.forEach((q, v) -> {
      if (!seenReady.contains(q)) {
        v.set(0, 0);
      }
    });
    dead.forEach((q, v) -> {
      if (!seenDead.contains(q)) {
        v.set(0, 0);
      }
    });
    lastSuccess.set(clock.instant().getEpochSecond());
  }

  /** Sets (registering on first sight) one queue's gauges; false past the queue limit. */
  private boolean queue(Map<String, Value> values, String items, String age, BacklogRow row) {
    Value v = values.get(row.queue());
    if (v == null) {
      if (values.size() >= MAX_QUEUES) {
        if (overflowLogged.compareAndSet(false, true)) {
          LOG.warn("More than {} event queues; further queues are not tagged", MAX_QUEUES);
        }
        return false;
      }
      Value created = new Value();
      v = values.computeIfAbsent(row.queue(), q -> created);
      if (v == created) {
        Gauge.builder(items, v, Value::items)
            .tag("queue", row.queue())
            .baseUnit("messages")
            .register(meters);
        Gauge.builder(age, v, Value::age)
            .tag("queue", row.queue())
            .baseUnit("seconds")
            .register(meters);
      }
    }
    v.set(row.items(), row.oldestAgeSeconds());
    return true;
  }
}
