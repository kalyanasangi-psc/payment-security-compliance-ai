package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.agentrun.internal.persistence.RunBatchStore.Progress;
import com.psc.core.shared.web.ApiException;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Divides a large standard into parts, so that no run stops at its limits because of the size of
 * the standard (ADR-0025 amendment 9): 500 tool calls, 200 steps, 30 minutes and 10 review
 * requests.
 */
@Component
class RunBatches {

  /** One requirement takes at most about 40 calls of a validation run, and one review request. */
  static final int VALIDATION = 8;

  /** One requirement takes at most 5 calls of a scoping run. */
  static final int SCOPING = 40;

  private static final Set<String> APPLIES = Set.of("applicable", "conditionally_applicable");

  private final RunBatchStore store;

  RunBatches(RunBatchStore store) {
    this.store = store;
  }

  /**
   * The next part for a run, or none when the run takes in the whole standard because it is small:
   * first what no run has dealt with, then what was looked at longest ago, in the order of the
   * catalogue. Never none because little is left, as the run would then start from the beginning.
   */
  List<String> next(Graph graph, UUID versionId) {
    return switch (graph) {
      case VALIDATION_GAPS -> {
        List<Progress> all =
            store.validation(versionId).stream()
                .filter(p -> APPLIES.contains(p.applicability()))
                .toList();
        List<Progress> open = all.stream().filter(p -> !"accepted".equals(p.approval())).toList();
        if (open.isEmpty() && !all.isEmpty()) {
          throw ApiException.conflict(
              "NOTHING_TO_ASSESS", "Every result is accepted; there is nothing left to assess");
        }
        yield all.size() <= VALIDATION ? List.of() : part(open, VALIDATION);
      }
      // Here the run itself leaves out what is decided.
      case SCOPING_APPLICABILITY -> {
        List<Progress> open =
            store.scoping(versionId).stream()
                .filter(p -> "undetermined".equals(p.applicability()))
                .toList();
        yield open.size() <= SCOPING ? List.of() : part(open, SCOPING);
      }
      default -> List.of();
    };
  }

  private static List<String> part(List<Progress> open, int size) {
    return open.stream()
        .sorted(
            Comparator.comparing(Progress::handled)
                .thenComparing(Progress::lastTry, Comparator.nullsFirst(Comparator.naturalOrder())))
        .limit(size)
        .map(Progress::requirementId)
        .toList();
  }
}
