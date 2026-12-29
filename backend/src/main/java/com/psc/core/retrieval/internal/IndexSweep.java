package com.psc.core.retrieval.internal;

import com.psc.core.retrieval.internal.persistence.SearchStore;
import com.psc.core.shared.events.EventScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Announces evidence again that never became searchable, for example after a long outage (V34). */
@Component
class IndexSweep {

  private static final Logger LOG = LoggerFactory.getLogger(IndexSweep.class);
  private static final int BATCH = 1000;

  private final SearchStore store;

  IndexSweep(SearchStore store) {
    this.store = store;
  }

  @Scheduled(
      scheduler = EventScheduler.NAME,
      initialDelayString = "${psc.search.sweep-initial-delay}",
      fixedDelayString = "${psc.search.sweep-interval}")
  void sweep() {
    int announced = store.announceUnindexed(BATCH);
    if (announced > 0) {
      LOG.warn("{} files are not searchable yet and are read again", announced);
    }
  }
}
