package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.agentrun.internal.persistence.RunBatchStore.Progress;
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
   * The next part for a run, or none when one run takes in all that is left: first what no run has
   * dealt with, then what was looked at longest ago, in the order of the catalogue.
   */
  List<String> next(Graph graph, UUID versionId) {
    return switch (graph) {
      case VALIDATION_GAPS ->
          part(
              store.validation(versionId).stream()
                  .filter(p -> APPLIES.contains(p.applicability()))
                  .filter(p -> !"accepted".equals(p.approval()))
                  .toList(),
              VALIDATION);
      case SCOPING_APPLICABILITY ->
          part(
              store.scoping(versionId).stream()
                  .filter(p -> "undetermined".equals(p.applicability()))
                  .toList(),
              SCOPING);
      default -> List.of();
    };
  }

  private static List<String> part(List<Progress> open, int size) {
    if (open.size() <= size) {
      return List.of();
    }
    return open.stream()
        .sorted(
            Comparator.comparing(Progress::handled)
                .thenComparing(Progress::lastTry, Comparator.nullsFirst(Comparator.naturalOrder())))
        .limit(size)
        .map(Progress::requirementId)
        .toList();
  }
}
