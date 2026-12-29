package com.psc.core.connections.internal;

import com.psc.core.connections.internal.persistence.ConnectionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Queues what is due and ends jobs whose collector disappeared. */
@Component
class CollectionQueue {

  private static final Logger LOG = LoggerFactory.getLogger(CollectionQueue.class);
  private static final int BATCH = 200;

  private final ConnectionStore store;
  private final boolean enabled;

  CollectionQueue(ConnectionStore store, @Value("${psc.collection.enabled:true}") boolean enabled) {
    this.store = store;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  void run() {
    int expired = store.expire(BATCH);
    if (expired > 0) {
      LOG.warn("Ended {} collection jobs without a collector", expired);
    }
    if (enabled) {
      store.queueDue(BATCH);
    }
  }
}
