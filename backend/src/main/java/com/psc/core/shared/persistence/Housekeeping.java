package com.psc.core.shared.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Bounded purges of expired rows (login requests after 10 minutes, idempotency keys after 24 hours,
 * domain-event rows after 90 days) through owner-defined functions, off the request path.
 */
@Component
class Housekeeping {

  private static final Logger LOG = LoggerFactory.getLogger(Housekeeping.class);
  private static final int BATCH = 1000;

  private final TenantJdbc jdbc;

  Housekeeping(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  @Scheduled(fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  @Transactional
  public void purge() {
    int logins =
        jdbc.sql("SELECT purge_login_requests(:b)").param("b", BATCH).query(Integer.class).single();
    int keys =
        jdbc.sql("SELECT purge_idempotency_keys(:b)")
            .param("b", BATCH)
            .query(Integer.class)
            .single();
    int challenges =
        jdbc.sql("SELECT purge_step_up_challenges(:b)")
            .param("b", BATCH)
            .query(Integer.class)
            .single();
    // Domain events (V21, DATA_MODEL R-OPS): relayed outbox rows, ledger rows and dead messages
    // older than 90 days.
    int events =
        jdbc.sql("SELECT purge_event_tables(:b)").param("b", BATCH).query(Integer.class).single();
    if (logins + keys + challenges + events > 0) {
      LOG.debug(
          "Purged {} login requests, {} idempotency keys, {} challenges, {} event rows",
          logins,
          keys,
          challenges,
          events);
    }
  }
}
