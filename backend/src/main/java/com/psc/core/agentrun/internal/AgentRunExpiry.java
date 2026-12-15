package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Expired;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ends runs still "running" after their segment deadline (increment 1.5d; security review 1.5c-2
 * I1): a lost runtime answer, an ambiguous commit or an undispatched start must not leave a run
 * running for ever. The runs are failed and audited in one short transaction (V15 {@code
 * expire_agent_runs}); then, with no transaction or connection held, the AI service is asked best
 * effort to cancel each thread. Tool calls and token refresh are already refused after the deadline
 * and for an ended run, so a cancel that does not arrive exposes nothing.
 */
@Component
public final class AgentRunExpiry {

  private static final Logger LOG = LoggerFactory.getLogger(AgentRunExpiry.class);

  /**
   * Bounded so that one sweep stays short: each cancel may wait for the runtime's deadline. The
   * sweep runs on {@link AgentRunScheduler}, never on the default scheduler's threads.
   */
  static final int BATCH = 50;

  /**
   * Wall-clock budget for one sweep's cancels (security review 1.5d M1): a slow but answering AI
   * service could otherwise hold the agent-run scheduler thread for BATCH request timeouts. Checked
   * before each cancel, so a sweep may overrun it by at most one request timeout.
   */
  static final Duration CANCEL_BUDGET = Duration.ofSeconds(10);

  private final AgentRunStore store;
  private final AgentRunService runs;
  private final TransactionTemplate transaction;

  AgentRunExpiry(
      AgentRunStore store, AgentRunService runs, PlatformTransactionManager transactionManager) {
    this.store = store;
    this.runs = runs;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** One sweep; returns the runs it ended. Not transactional itself: the cancels follow commit. */
  @Scheduled(
      scheduler = AgentRunScheduler.NAME,
      fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  public List<Expired> expire() {
    List<Expired> expired = transaction.execute(status -> store.expireDue(BATCH));
    if (expired == null || expired.isEmpty()) {
      return List.of();
    }
    LOG.info("Ended {} agent runs past their segment deadline", expired.size());
    long deadline = System.nanoTime() + CANCEL_BUDGET.toNanos();
    int sent = 0;
    for (Expired run : expired) {
      if (System.nanoTime() - deadline > 0) {
        LOG.warn(
            "Cancel budget of this sweep spent; {} cancels of expired runs not sent",
            expired.size() - sent);
        break;
      }
      if (!runs.compensate(run.threadId())) {
        // The runtime is not answering: do not hold the scheduler thread for every remaining
        // deadline. The runs stay failed; their tool calls are refused either way.
        LOG.warn(
            "AI runtime did not confirm the cancel of thread {}; {} cancels not sent",
            run.threadId(),
            expired.size() - sent - 1);
        break;
      }
      sent++;
    }
    return expired;
  }
}
