package com.psc.core.shared.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.psc.core.shared.events.persistence.EventQueueStore;
import com.psc.core.shared.events.persistence.EventQueueStore.BacklogRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Behaviour of the backlog gauges without a database (review of V23, L4 and L6): no heartbeat
 * before the first read, a failed read keeps the values and the heartbeat, and the queue tag limit.
 */
class EventBacklogMetricsUnitTest {

  private static final Instant T0 = Instant.parse("2026-12-21T00:00:00Z");

  /** A store whose backlog read is supplied by the test. */
  private static final class StubStore extends EventQueueStore {
    private Supplier<List<BacklogRow>> next = List::of;

    StubStore() {
      super(null);
    }

    @Override
    public List<BacklogRow> backlog() {
      return next.get();
    }
  }

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final StubStore store = new StubStore();
  private final EventBacklogMetrics metrics =
      new EventBacklogMetrics(store, meters, Clock.fixed(T0, ZoneOffset.UTC));

  private double heartbeat() {
    return meters.get(EventBacklogMetrics.LAST_SUCCESS).gauge().value();
  }

  @Test
  void noHeartbeatBeforeTheFirstRead() {
    assertThat(heartbeat()).isNaN();
  }

  @Test
  void aFailedReadKeepsTheValuesAndTheHeartbeat() {
    store.next = () -> List.of(new BacklogRow("outbox", null, 7, 120), row("ready", "q.a", 3, 60));
    metrics.refresh();
    assertThat(heartbeat()).isEqualTo(T0.getEpochSecond());

    IllegalStateException failure = new IllegalStateException("database unavailable");
    store.next =
        () -> {
          throw failure;
        };
    Throwable thrown = catchThrowable(metrics::refresh);

    assertThat(thrown).isSameAs(failure);
    assertThat(heartbeat()).isEqualTo(T0.getEpochSecond());
    assertThat(meters.get(EventBacklogMetrics.OUTBOX_ITEMS).gauge().value()).isEqualTo(7);
    assertThat(meters.get(EventBacklogMetrics.OUTBOX_AGE).gauge().value()).isEqualTo(120);
    assertThat(meters.get(EventBacklogMetrics.READY_ITEMS).tag("queue", "q.a").gauge().value())
        .isEqualTo(3);
  }

  @Test
  void atMostThirtyTwoQueuesAreTagged() {
    List<BacklogRow> rows = new ArrayList<>();
    for (int i = 0; i <= EventBacklogMetrics.MAX_QUEUES; i++) {
      rows.add(row("ready", "q." + i, 1, 1));
    }
    store.next = () -> rows;
    metrics.refresh();

    assertThat(meters.find(EventBacklogMetrics.READY_ITEMS).gauges())
        .hasSize(EventBacklogMetrics.MAX_QUEUES);
    assertThat(
            meters
                .find(EventBacklogMetrics.READY_ITEMS)
                .tag("queue", "q." + EventBacklogMetrics.MAX_QUEUES)
                .gauge())
        .isNull();
    assertThat(heartbeat()).isEqualTo(T0.getEpochSecond());
  }

  private static BacklogRow row(String kind, String queue, long items, double age) {
    return new BacklogRow(kind, queue, items, age);
  }
}
