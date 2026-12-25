package com.psc.core.evidence.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.internal.persistence.UploadSweepStore.Backlog;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The sweep's metrics (alarm D-13): values, and what a failed read leaves behind. */
class UploadExpiryTest {

  private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");

  /** A sweep without a database. */
  private static final class FakeSweep extends UploadSweep {
    private boolean down;

    FakeSweep() {
      super(null);
    }

    @Override
    public List<String> failOverdue(int batch) {
      return List.of("not_received_in_time", "not_finished_in_time");
    }

    @Override
    public Backlog backlog() {
      if (down) {
        throw new IllegalStateException("database down");
      }
      return new Backlog(3, 75_600);
    }
  }

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeSweep sweep = new FakeSweep();
  private final UploadExpiry expiry =
      new UploadExpiry(sweep, meters, Clock.fixed(NOW, ZoneOffset.UTC));

  private double gauge(String name) {
    return meters.get(name).gauge().value();
  }

  @Test
  void expiredUploadsAreCounted() {
    expiry.expire();
    expiry.expire();
    assertThat(meters.get(UploadExpiry.EXPIRED).counter().count()).isEqualTo(4);
  }

  @Test
  void theBacklogIsPublishedAndAFailedReadDoesNotLookFresh() {
    assertThat(gauge(UploadExpiry.LAST_SUCCESS)).isNaN();
    sweep.down = true;
    assertThatThrownBy(expiry::measure).isInstanceOf(IllegalStateException.class);
    assertThat(gauge(UploadExpiry.LAST_SUCCESS)).isNaN();
    sweep.down = false;
    expiry.measure();
    assertThat(gauge(UploadExpiry.DUE)).isEqualTo(3);
    assertThat(gauge(UploadExpiry.OLDEST_AGE)).isEqualTo(75_600);
    assertThat(gauge(UploadExpiry.LAST_SUCCESS)).isEqualTo(NOW.getEpochSecond());
  }
}
