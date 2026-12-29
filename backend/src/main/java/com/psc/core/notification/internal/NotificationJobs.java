package com.psc.core.notification.internal;

import com.psc.core.notification.internal.persistence.NotificationStore;
import com.psc.core.shared.events.EventScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Announces what is due soon or overdue, and deletes old notices. It runs every hour rather than
 * once a day, so that a restart never skips a day; each item is announced once per stage (V32).
 */
@Component
class NotificationJobs {

  private static final Logger LOG = LoggerFactory.getLogger(NotificationJobs.class);
  private static final int BATCH = 1000;

  private final NotificationStore store;

  NotificationJobs(NotificationStore store) {
    this.store = store;
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      initialDelayString = "${psc.notification.reminder-initial-delay:PT1M}",
      fixedDelayString = "${psc.notification.reminder-interval:PT1H}")
  void remind() {
    int raised = 0;
    for (int round = 0; round < 50; round++) {
      int now = store.raiseReminders(BATCH);
      raised += now;
      if (now < BATCH) {
        break;
      }
    }
    if (raised > 0) {
      LOG.info("Announced {} items that are due soon or overdue", raised);
    }
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      initialDelayString = "${psc.notification.reminder-initial-delay:PT1M}",
      fixedDelayString = "${psc.notification.reminder-interval:PT1H}")
  void purge() {
    store.purge(BATCH);
  }
}
