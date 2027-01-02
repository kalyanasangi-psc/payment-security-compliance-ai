package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.agentrun.LedRuns;
import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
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
  private final TransactionTemplate transactions;
  private final AgentRuntime runtime;
  private final boolean off;

  LedRunsService(
      AgentRunService runs,
      AgentRunStore store,
      RunBatchStore batchStore,
      RunBatches batches,
      VersionLookup versions,
      PlatformTransactionManager transactionManager,
      AgentRuntime runtime,
      @Value("${psc.agent-runtime.mode:}") String mode) {
    this.runs = runs;
    this.store = store;
    this.batchStore = batchStore;
    this.batches = batches;
    this.versions = versions;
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
  public Outcome proceed(UUID assessmentId, Work work) {
    try {
      Next next = transactions.execute(s -> next(assessmentId, work));
      if (next.accepted() == null) {
        return next.answer();
      }
      // Outside the transaction, like a run started by hand.
      runs.dispatch(next.accepted().dispatch());
      return Outcome.WORKING;
    } catch (ApiException e) {
      if (NO_ROOM_CODES.contains(e.code())) {
        return Outcome.NO_ROOM;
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

  private Next next(UUID assessmentId, Work work) {
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    Graph graph = graph(work);
    List<Run> active = store.active(version.versionId(), graph.code());
    for (Run run : active) {
      if ("interrupted".equals(run.status())) {
        return goOn(assessmentId, run);
      }
    }
    Optional<String> paused = store.paused(version.versionId(), graph.code());
    if (paused.isPresent()) {
      return new Next(
          "spending_limit".equals(paused.get()) ? Outcome.NO_ROOM : Outcome.UNAVAILABLE, null);
    }
    int atOnce = work == Work.SECOND_OPINION ? OPINIONS_AT_ONCE : 1;
    if (active.size() >= atOnce) {
      return new Next(Outcome.WORKING, null);
    }
    return switch (work) {
      case DISCOVERY ->
          batchStore.unread(version.versionId(), RunBatches.TRIES)
              ? start(assessmentId, graph, null, List.of())
              : nothing(active);
      case SCOPING, PLANNING, VALIDATION -> {
        List<String> due = batches.due(graph, version.versionId());
        // Also without an open requirement: the same run looks at the components.
        boolean components =
            work == Work.SCOPING && batchStore.unscoped(version.versionId(), RunBatches.TRIES);
        yield due.isEmpty() && !components
            ? nothing(active)
            : start(assessmentId, graph, null, due);
      }
      case SECOND_OPINION -> {
        List<String> due = batchStore.withoutOpinion(version.versionId(), RunBatches.TRIES);
        yield due.isEmpty() ? nothing(active) : start(assessmentId, graph, due.get(0), List.of());
      }
    };
  }

  private Next start(UUID assessmentId, Graph graph, String requirementId, List<String> part) {
    return new Next(null, runs.start(assessmentId, graph.code(), requirementId, part));
  }

  private static Next nothing(List<Run> active) {
    return new Next(active.isEmpty() ? Outcome.NOTHING_LEFT : Outcome.WORKING, null);
  }

  /**
   * An interrupted run was lost with its AI worker or stopped at a limit. It goes on where it was;
   * one that keeps stopping ends, and what it did not finish is due once more.
   */
  private Next goOn(UUID assessmentId, Run run) {
    if (!run.initiatedBy().equals(TenantContextHolder.require().userId().orElse(null))) {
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
    };
  }
}
