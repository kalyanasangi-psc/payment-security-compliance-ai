package com.psc.core.testing.internal;

import com.psc.core.testing.internal.persistence.TestJobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Ends tests whose service disappeared or never took them. */
@Component
class TestJobQueue {

  private static final Logger LOG = LoggerFactory.getLogger(TestJobQueue.class);
  private static final int BATCH = 200;

  private final TestJobStore jobs;

  TestJobQueue(TestJobStore jobs) {
    this.jobs = jobs;
  }

  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  void run() {
    int expired = jobs.expire(BATCH);
    if (expired > 0) {
      LOG.warn("Ended {} security tests without a testing service", expired);
    }
  }
}
