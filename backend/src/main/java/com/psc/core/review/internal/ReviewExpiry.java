package com.psc.core.review.internal;

import com.psc.core.review.internal.persistence.ReviewStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** FR-REV-03(a): assignments not decided before they expire return to the queue. */
@Component
class ReviewExpiry {

  private static final Logger LOG = LoggerFactory.getLogger(ReviewExpiry.class);
  private static final int BATCH = 500;

  private final ReviewStore store;

  ReviewExpiry(ReviewStore store) {
    this.store = store;
  }

  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  @Transactional
  public void requeue() {
    int requeued = store.requeueExpired(BATCH);
    if (requeued > 0) {
      LOG.debug("Returned {} expired review assignments to the queue", requeued);
    }
  }
}
