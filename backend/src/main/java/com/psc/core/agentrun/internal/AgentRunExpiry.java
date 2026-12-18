package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Expired;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.OwedCancel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ends runs still "running" after their segment deadline (increment 1.5d; security review 1.5c-2
 * I1): a lost runtime answer, an ambiguous commit or an undispatched start must not leave a run
 * running for ever. The runs are failed and audited in one short transaction (V15 {@code
 * expire_agent_runs}); then, with no transaction or connection held, the AI service is asked to
 * cancel each thread, and a cancel it does not confirm is retried by later sweeps (V16). Tool calls
 * and token refresh are already refused after the deadline and for an ended run, so a cancel that
 * does not arrive exposes nothing; retrying it stops an orphaned graph spending gateway budget.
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
  private final AgentRuntime runtime;
  private final TransactionTemplate transaction;
  private final boolean resumeLostSegments;

  AgentRunExpiry(
      AgentRunStore store,
      AgentRunService runs,
      AgentRuntime runtime,
      PlatformTransactionManager transactionManager,
      @Value("${psc.agent-run.resume-lost-segments:false}") boolean resumeLostSegments) {
    this.store = store;
    this.runs = runs;
    this.runtime = runtime;
    this.resumeLostSegments = resumeLostSegments;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * One sweep; returns the runs it ended. Not transactional itself: the cancels follow commit.
   *
   * <p>Every expired run owes the AI service a cancel, recorded durably with the expiry (V16) and
   * cleared only once the AI service confirms it. This sweep first sends the cancels of the runs it
   * has just ended, then retries older ones it claims (each leased with a backoff, so concurrent
   * sweeps never send the same one at the same time), within the same budget. The database gives up
   * on a cancel after 8 attempts or 6 hours, audited in the run's tenant as {@code
   * agentRunCancelAbandoned}. Each cancel carries its claim number, so a settle that comes after
   * its lease ran out and another sweep re-claimed the cancel changes nothing.
   */
  @Scheduled(
      scheduler = AgentRunScheduler.NAME,
      fixedDelayString = "${psc.housekeeping.interval:PT1M}")
  public List<Expired> expire() {
    List<Expired> expired =
        transaction.execute(status -> store.expireDue(BATCH, resumeLostSegments));
    expired = expired == null ? List.of() : expired;
    if (!expired.isEmpty()) {
      LOG.info("Ended {} agent runs past their segment deadline", expired.size());
    }
    // Lost runs nobody resumed within 7 days, or whose version closed (V20): failed, owed a cancel.
    List<Expired> lost = transaction.execute(status -> store.endLost(BATCH));
    lost = lost == null ? List.of() : lost;
    if (!lost.isEmpty()) {
      LOG.info("Ended {} lost agent runs that can no longer be resumed", lost.size());
    }
    List<OwedCancel> owed = new ArrayList<>();
    // A run ended above is owed a cancel (or, when lost, a stop) already claimed once by this
    // sweep.
    expired.forEach(run -> owed.add(run.owed()));
    lost.forEach(run -> owed.add(run.owed()));
    List<OwedCancel> retries = transaction.execute(status -> store.claimCancels(BATCH));
    owed.addAll(retries == null ? List.of() : retries);
    if (owed.isEmpty()) {
      return expired;
    }
    List<OwedCancel> confirmed = new ArrayList<>();
    List<OwedCancel> stopping = new ArrayList<>();
    int[] attempted = {0};
    try {
      sendCancels(owed, confirmed, stopping, attempted);
    } finally {
      // Also after an unexpected failure of a cancel: that one is counted (attempted before the
      // call), so a cancel that always fails still runs out of attempts.
      settle(confirmed, List.copyOf(owed.subList(attempted[0], owed.size())), stopping);
    }
    return expired;
  }

  /**
   * Sends the cancels in order, outside any transaction, until one is not confirmed or the budget
   * is spent. {@code attempted[0]} counts each cancel before it is sent; the confirmed ones are
   * added to {@code confirmed}.
   */
  private void sendCancels(
      List<OwedCancel> owed,
      List<OwedCancel> confirmed,
      List<OwedCancel> stopping,
      int[] attempted) {
    long deadline = System.nanoTime() + CANCEL_BUDGET.toNanos();
    for (OwedCancel cancel : owed) {
      if (System.nanoTime() - deadline > 0) {
        LOG.warn(
            "Cancel budget of this sweep spent; {} cancels of expired runs left for a later sweep",
            owed.size() - attempted[0]);
        return;
      }
      attempted[0]++;
      if (cancel.stop()) {
        // A lost segment's stop (ADR-0003 amendment 2): STOPPING means its old worker is still
        // running; that is pending, not unavailability, so the sweep goes on (round 2 M1).
        AgentRuntime.StopAnswer answer = stop(cancel);
        if (answer == AgentRuntime.StopAnswer.CONFIRMED) {
          confirmed.add(cancel);
          continue;
        }
        if (answer == AgentRuntime.StopAnswer.STOPPING) {
          stopping.add(cancel);
          continue;
        }
        LOG.warn(
            "AI runtime did not answer the stop of thread {}; {} left for a later sweep",
            cancel.threadId(),
            owed.size() - attempted[0] + 1);
        return;
      }
      if (!runs.compensate(cancel.threadId())) {
        // The runtime is not answering: do not hold the agent-run scheduler thread for every
        // remaining deadline. The cancels stay pending and are retried by a later sweep; the
        // runs stay failed and their tool calls are refused either way.
        LOG.warn(
            "AI runtime did not confirm the cancel of thread {}; {} cancels left for a later sweep",
            cancel.threadId(),
            owed.size() - attempted[0] + 1);
        return;
      }
      confirmed.add(cancel);
    }
  }

  /** Sends one stop outside any transaction; null when the runtime did not answer. */
  private AgentRuntime.StopAnswer stop(OwedCancel stop) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("The AI runtime is called only outside a transaction");
    }
    try {
      return runtime.stop(stop.threadId(), stop.segment());
    } catch (AgentRuntime.AgentRuntimeUnavailable e) {
      return null;
    }
  }

  /**
   * Settles in a short transaction of its own. A database failure here is logged, not thrown, so it
   * never hides a failure of the cancels: the claims stay leased and counted, and their cancels are
   * sent again once the lease runs out (the AI service's cancel is idempotent).
   */
  private void settle(
      List<OwedCancel> confirmed, List<OwedCancel> unsent, List<OwedCancel> stopping) {
    try {
      transaction.executeWithoutResult(status -> store.settleCancels(confirmed, unsent, stopping));
    } catch (DataAccessException | TransactionException e) {
      LOG.warn(
          "Could not settle {} confirmed and {} unsent cancels of expired runs ({})",
          confirmed.size(),
          unsent.size(),
          e.getClass().getSimpleName());
    }
  }
}
