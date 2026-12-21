package com.psc.core.shared.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The backlog gauges (V23; ALARMS.md D-08, D-11 and D-12) in the application's registry: one
 * refresh publishes the ready and dead aggregates of a queue under its tag and moves the heartbeat;
 * once the queue is empty its gauges read 0 rather than disappearing. Uses its own queue name.
 */
class EventBacklogMetricsTest extends IntegrationTest {

  private static final String QUEUE = "test.backlog-metrics";

  @Autowired EventBacklogMetrics metrics;
  @Autowired MeterRegistry meters;

  private final UUID ready = UUID.randomUUID();
  private final UUID dead = UUID.randomUUID();

  @AfterEach
  void cleanUp() {
    Fixtures.exec("DELETE FROM psc.event_message WHERE queue = ?", QUEUE);
  }

  private double gauge(String name) {
    return meters.get(name).tag("queue", QUEUE).gauge().value();
  }

  @Test
  void refreshPublishesTheBacklogAndClearsIt() {
    Fixtures.Tenant tenant = Fixtures.tenant("Backlog metrics");
    Fixtures.exec(
        "INSERT INTO psc.event_message (queue, message_id, tenant_id, event_type, envelope,"
            + " visible_at) VALUES (?, ?, ?, 'assessment.created', '{}',"
            + " now() - interval '20 minutes')",
        QUEUE,
        ready,
        tenant.id());
    Fixtures.exec(
        "INSERT INTO psc.event_message (queue, message_id, tenant_id, event_type, envelope,"
            + " dead_at, dead_reason) VALUES (?, ?, ?, 'assessment.created', '{}',"
            + " now() - interval '1 hour', 'invalid_envelope')",
        QUEUE,
        dead,
        tenant.id());
    long before = Instant.now().getEpochSecond();

    metrics.refresh();

    assertThat(gauge(EventBacklogMetrics.READY_ITEMS)).isEqualTo(1);
    assertThat(gauge(EventBacklogMetrics.READY_AGE)).isBetween(1200.0, 3600.0);
    assertThat(gauge(EventBacklogMetrics.DEAD_ITEMS)).isEqualTo(1);
    assertThat(gauge(EventBacklogMetrics.DEAD_AGE)).isBetween(3600.0, 7200.0);
    assertThat(meters.get(EventBacklogMetrics.OUTBOX_ITEMS).gauge().value()).isNotNegative();
    assertThat(meters.get(EventBacklogMetrics.LAST_SUCCESS).gauge().value())
        .isGreaterThanOrEqualTo(before);

    Fixtures.exec("DELETE FROM psc.event_message WHERE queue = ?", QUEUE);
    metrics.refresh();

    assertThat(gauge(EventBacklogMetrics.READY_ITEMS)).isZero();
    assertThat(gauge(EventBacklogMetrics.READY_AGE)).isZero();
    assertThat(gauge(EventBacklogMetrics.DEAD_ITEMS)).isZero();
    assertThat(gauge(EventBacklogMetrics.DEAD_AGE)).isZero();
  }
}
