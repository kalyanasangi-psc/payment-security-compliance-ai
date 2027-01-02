package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.agentrun.LedRuns;
import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Ended;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.commercial.Quota;
import com.psc.core.reporting.ReportDrafts;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link LedRuns}: one run after the other, second opinions two at a time. */
@Component
class LedRunsService implements LedRuns {

  private static final Logger LOG = LoggerFactory.getLogger(LedRunsService.class);

  /** One place of the company's three stays free for what people start. */
  private static final int OPINIONS_AT_ONCE = 2;

  /** A run that stopped at a limit goes on this often, then its rest gets a new run. */
  private static final int SEGMENTS = 4;

  /** So many runs in a row that ended early by their own account. */
  static final int GIVES_UP = 5;

  private static final Set<String> NO_ROOM_CODES = Set.of("QUOTA_EXCEEDED", "PLAN_ENDED");

  private static final Set<String> TRY_LATER =
      Set.of(
          "STOP_PENDING",
          "PREVIOUS_SEGMENT_ACTIVE",
          "RUN_ALREADY_ACTIVE",
          "RUN_NOT_INTERRUPTED",
          "RUN_ENDED");

  /** What to do next; exactly one is set, or {@code answer} alone. */
  private record Next(Outcome answer, AgentRunService.Accepted accepted) {}

  private final AgentRunService runs;
  private final AgentRunStore store;
  private final RunBatchStore batchStore;
  private final RunBatches batches;
  private final VersionLookup versions;
  private final ReportDrafts drafts;
  private final TransactionTemplate transactions;
  private final AgentRuntime runtime;
  private final boolean off;

  LedRunsService(
      AgentRunService runs,
      AgentRunStore store,
      RunBatchStore batchStore,
      RunBatches batches,
      VersionLookup versions,
      ReportDrafts drafts,
      PlatformTransactionManager transactionManager,
      AgentRuntime runtime,
      @Value("${psc.agent-runtime.mode:}") String mode) {
    this.runs = runs;
    this.store = store;
    this.batchStore = batchStore;
    this.batches = batches;
    this.versions = versions;
    this.drafts = drafts;
    this.transactions = new TransactionTemplate(transactionManager);
    this.runtime = runtime;
    this.off = "off".equals(mode);
  }

  @Override
  public boolean available() {
    if (off) {
      return false;
    }
    try {
      // Known as soon as a service is configured; asks nothing of it.
      return !runtime.certificateThumbprint().isBlank();
    } catch (AgentRuntimeUnavailable e) {
      return false;
    }
  }

  @Override
  public Progress progress(UUID versionId) {
    return batches.progress(versionId);
  }

  @Override
  public Outcome proceed(UUID assessmentId, UUID versionId, Work work) {
    try {
      Next next = transactions.execute(s -> next(assessmentId, versionId, work));
      if (next.accepted() == null) {
        return next.answer();
      }
      // Outside the transaction, like a run started by hand.
      runs.dispatch(next.accepted().dispatch());
      return Outcome.WORKING;
    } catch (ApiException e) {
      if (NO_ROOM_CODES.contains(e.code())) {
        return Quota.AI_COST.code().equals(e.properties().get("quota"))
            ? Outcome.NO_MONEY
            : Outcome.NO_ROOM;
      }
      if (TRY_LATER.contains(e.code())) {
        return Outcome.WORKING;
      }
      if ("AI_RUNTIME_UNAVAILABLE".equals(e.code())) {
        return Outcome.UNAVAILABLE;
      }
      LOG.warn("A led AI run was refused: {}", e.code());
      throw e;
    }
  }

  private Next next(UUID assessmentId, UUID versionId, Work work) {
    VersionContext version =
        versions
            .current(assessmentId)
            .filter(v -> v.versionId().equals(versionId))
            .orElseThrow(ApiException::notFound);
    Graph graph = graph(work);
    List<Run> active = store.active(version.versionId(), graph.code());
    for (Run run : active) {
      if ("interrupted".equals(run.status())) {
        return goOn(assessmentId, run);
      }
    }
    int atOnce = work == Work.SECOND_OPINION ? OPINIONS_AT_ONCE : 1;
    if (active.size() >= atOnce) {
      return new Next(Outcome.WORKING, null);
    }
    return switch (work) {
      case DISCOVERY ->
          batchStore.unread(version.versionId(), RunBatches.TRIES)
              ? start(version, graph, null, List.of())
              : nothing(active);
      case SCOPING, PLANNING, VALIDATION -> {
        List<String> due = batches.due(graph, version.versionId());
        // Also without an open requirement: the same run looks at the components.
        boolean components =
            work == Work.SCOPING && batchStore.unscoped(version.versionId(), RunBatches.TRIES);
        yield due.isEmpty() && !components ? nothing(active) : start(version, graph, null, due);
      }
      case REPORTING ->
          drafts.described(version)
                  || batchStore.reportTries(version.versionId()) >= RunBatches.TRIES
              ? nothing(active)
              : start(version, graph, null, List.of());
      case SECOND_OPINION -> {
        List<String> due = batchStore.withoutOpinion(version.versionId(), RunBatches.TRIES);
        yield due.isEmpty() ? nothing(active) : start(version, graph, due.get(0), List.of());
      }
    };
  }

  /**
   * After a run that ended early, for lack of money or of a model, the next one waits longer each
   * time. The AI service alone says why it ended, and each try may cost money: so the tries end.
   */
  private static Optional<Outcome> paused(List<Ended> failed) {
    if (failed.isEmpty()) {
      return Optional.empty();
    }
    boolean money = "spending_limit".equals(failed.get(0).why());
    // A service that took up nothing used nothing: it may come back at any time.
    if (failed.stream().filter(Ended::said).count() >= GIVES_UP) {
      return Optional.of(Outcome.KEEPS_FAILING);
    }
    Duration pause =
        (money ? Duration.ofMinutes(15) : Duration.ofMinutes(1))
            .multipliedBy(1L << Math.min(failed.size() - 1, 4));
    return failed.get(0).ago().compareTo(pause) < 0
        ? Optional.of(money ? Outcome.NO_MONEY : Outcome.UNAVAILABLE)
        : Optional.empty();
  }

  /** Only here, where a run is due: what people finished themselves needs no further try. */
  private Next start(VersionContext version, Graph graph, String requirementId, List<String> part) {
    return paused(store.failedInARow(version.versionId(), graph.code()))
        .map(why -> new Next(why, null))
        .orElseGet(() ->
            new Next(null, runs.start(version.assessmentId(), graph.code(), requirementId, part)));
  }

  private static Next nothing(List<Run> active) {
    return new Next(active.isEmpty() ? Outcome.NOTHING_LEFT : Outcome.WORKING, null);
  }

  /**
   * An interrupted run was lost with its AI worker or stopped at a limit. It goes on where it was;
   * one that keeps stopping ends, and what it did not finish is due once more.
   */
  private Next goOn(UUID assessmentId, Run run) {
    TenantContext me = TenantContextHolder.require();
    if (!run.initiatedBy().equals(me.userId().orElse(null))
        || !run.membershipId().equals(me.membershipId().orElse(null))) {
      return new Next(Outcome.OTHER_RUN, null);
    }
    return new Next(
        null,
        run.segmentNo() < SEGMENTS
            ? runs.resume(assessmentId, run.id())
            : runs.cancel(assessmentId, run.id()));
  }

  private static Graph graph(Work work) {
    return switch (work) {
      case DISCOVERY -> Graph.DISCOVERY;
      case SCOPING -> Graph.SCOPING_APPLICABILITY;
      case PLANNING -> Graph.PLANNING_COLLECTION;
      case VALIDATION -> Graph.VALIDATION_GAPS;
      case SECOND_OPINION -> Graph.VERIFICATION;
      case REPORTING -> Graph.REPORTING;
    };
  }
}
