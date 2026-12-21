package com.psc.core.shared.events;

import com.psc.core.shared.events.persistence.EventQueueStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Purges domain-event rows past their retention (DATA_MODEL R-OPS, 90 days: relayed outbox rows,
 * ledger rows and dead messages) as {@code psc_events} (V22), bounded per run, on the event
 * scheduler.
 */
@Component
public class EventHousekeeping {

  private static final Logger LOG = LoggerFactory.getLogger(EventHousekeeping.class);
  static final int BATCH = 1000;

  private final EventQueueStore store;

  EventHousekeeping(EventQueueStore store) {
    this.store = store;
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      fixedDelayString = "${psc.housekeeping.interval:PT1M}",
      initialDelayString = "${psc.housekeeping.interval:PT1M}")
  public void purge() {
    int purged = store.purge(BATCH);
    if (purged > 0) {
      LOG.debug("Purged {} domain-event rows", purged);
    }
  }
}
