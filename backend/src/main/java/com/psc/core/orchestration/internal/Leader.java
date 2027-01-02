package com.psc.core.orchestration.internal;

import com.psc.core.identityaccess.PersonInAbsence;
import com.psc.core.orchestration.internal.persistence.LeadStore;
import com.psc.core.orchestration.internal.persistence.LeadStore.Claim;
import com.psc.core.shared.web.ApiException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;

/**
 * Looks at the led assessments that are due, whoever waited longest first. Several Core instances
 * share the work through a lease; one that crashed leaves it after five minutes.
 */
@Component
class Leader {

  private static final Logger LOG = LoggerFactory.getLogger(Leader.class);

  /** At most so many looks before the scheduler gets its thread back. */
  private static final int AT_ONCE = 200;

  private final LeadStore store;
  private final PersonInAbsence persons;
  private final LeadSteps steps;
  private final TransactionTemplate transactions;

  Leader(
      LeadStore store,
      PersonInAbsence persons,
      LeadSteps steps,
      PlatformTransactionManager transactionManager) {
    this.store = store;
    this.persons = persons;
    this.steps = steps;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  @Scheduled(
      scheduler = LeadScheduler.NAME,
      initialDelayString = "${psc.ai-lead.interval:PT3S}",
      fixedDelayString = "${psc.ai-lead.interval:PT3S}")
  void run() {
    for (int i = 0; i < AT_ONCE; i++) {
      if (!once()) {
        return;
      }
    }
  }

  /** One look at one assessment; false when none is due. */
  boolean once() {
    Optional<Claim> claimed = store.claim();
    if (claimed.isEmpty()) {
      return false;
    }
    Claim claim = claimed.get();
    persons.call(
        claim.versionId(),
        claim.lease(),
        () -> {
          OffsetDateTime since = since(claim);
          settle(claim, since, look(claim));
          return true;
        },
        () -> {
          settle(claim, since(claim), Wait.later(Wait.RIGHTS_MISSING, null, Duration.ofMinutes(1)));
          return true;
        });
    return true;
  }

  private Wait look(Claim claim) {
    try {
      return steps.next(claim.versionId());
    } catch (ApiException
        | DataAccessException
        | TransactionException
        | IllegalStateException
        | IllegalArgumentException
        | NoSuchElementException
        | JacksonException e) {
      // One assessment that cannot go on stops no other. No text: it could quote content.
      LOG.warn(
          "A led assessment could not go on: {}",
          e instanceof ApiException refused ? refused.code() : e.getClass().getSimpleName());
      return Wait.later("retrying", null, Duration.ofMinutes(1));
    }
  }

  /** When it was switched on last: tells whether somebody did so again during the work. */
  private OffsetDateTime since(Claim claim) {
    return transactions.execute(s -> store.find(claim.versionId()).orElseThrow().since());
  }

  private void settle(Claim claim, OffsetDateTime since, Wait wait) {
    transactions.executeWithoutResult(s -> {
      if (Wait.ENDED.equals(wait.code())) {
        store.switchOff(claim.versionId(), Wait.ENDED);
      } else {
        store.settle(claim, since, wait.code(), wait.step(), wait.again());
      }
    });
  }
}
