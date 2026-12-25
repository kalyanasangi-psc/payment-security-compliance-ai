package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.UploadSweepStore.Backlog;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Core's part of the sweep for stuck uploads (ADR-0010 amendment 10, FR-ING-09): fails uploads that
 * have no outcome 12 hours after their creation, and publishes how far the deletion of originals
 * and parser output is behind (alarm D-13). Core measures this itself, so a sweeper that does not
 * run raises the alarm as well as one that fails.
 */
@Component
class UploadExpiry {

  static final String EXPIRED = "psc.evidence.uploads.expired";
  static final String DUE = "psc.evidence.cleanup.due";
  static final String OLDEST_AGE = "psc.evidence.cleanup.oldest_age";
  static final String LAST_SUCCESS = "psc.evidence.cleanup.last_success";

  private static final Logger LOG = LoggerFactory.getLogger(UploadExpiry.class);
  private static final int BATCH = 500;

  private final UploadSweep sweep;
  private final Clock clock;
  private final Counter expired;
  private final AtomicReference<Backlog> backlog = new AtomicReference<>(new Backlog(0, 0));
  private final AtomicLong lastSuccess = new AtomicLong();

  @Autowired
  UploadExpiry(UploadSweep sweep, MeterRegistry meters) {
    this(sweep, meters, Clock.systemUTC());
  }

  UploadExpiry(UploadSweep sweep, MeterRegistry meters, Clock clock) {
    this.sweep = sweep;
    this.clock = clock;
    this.expired =
        Counter.builder(EXPIRED)
            .description("Uploads failed because they had no outcome after 12 hours")
            .register(meters);
    Gauge.builder(DUE, backlog, b -> b.get().due())
        .description("Uploads whose original and parser output are due for deletion")
        .baseUnit("uploads")
        .register(meters);
    Gauge.builder(OLDEST_AGE, backlog, b -> b.get().oldestAgeSeconds())
        .description("Age of the oldest upload whose objects are not confirmed deleted")
        .baseUnit("seconds")
        .register(meters);
    // NaN (no data) until the first successful read, as EventBacklogMetrics.
    Gauge.builder(LAST_SUCCESS, lastSuccess, v -> v.get() == 0 ? Double.NaN : v.get())
        .description("Epoch second of the last successful read of the clean-up backlog")
        .baseUnit("seconds")
        .register(meters);
  }

  /** The counter grows only after the transaction has committed. */
  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  void expire() {
    List<String> reasons = sweep.failOverdue(BATCH);
    if (!reasons.isEmpty()) {
      expired.increment(reasons.size());
      LOG.warn("Failed {} uploads without an outcome after 12 hours", reasons.size());
    }
  }

  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  void measure() {
    backlog.set(sweep.backlog());
    lastSuccess.set(clock.instant().getEpochSecond());
  }
}
