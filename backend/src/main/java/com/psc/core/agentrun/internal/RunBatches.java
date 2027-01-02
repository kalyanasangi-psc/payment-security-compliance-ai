package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.LedRuns;
import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.agentrun.internal.persistence.RunBatchStore.Progress;
import java.util.ArrayList;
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

  /** What so many runs did not finish is left to a person. */
  static final int TRIES = 2;

  private static final Set<String> CONCLUDED = Set.of("satisfied", "not_satisfied");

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

  /** What is due in an assessment Core leads, as the next part; empty when nothing is. */
  List<String> due(Graph graph, UUID versionId) {
    boolean scoping = graph == Graph.SCOPING_APPLICABILITY;
    return (scoping ? store.scoping(versionId) : store.validation(versionId))
        .stream()
            .filter(p -> scoping ? "undetermined".equals(p.applicability()) : toJudge(p))
            .filter(p -> !p.handled() && p.tries() < TRIES)
            .limit(scoping ? SCOPING : VALIDATION)
            .map(Progress::requirementId)
            .toList();
  }

  /** A conclusion of the AI waits for an assessor, so one that stands is a person's. */
  private static boolean toJudge(Progress p) {
    return APPLIES.contains(p.applicability()) && !decided(p);
  }

  private static boolean decided(Progress p) {
    return "accepted".equals(p.approval()) || CONCLUDED.contains(p.finding());
  }

  /** How far the judgement has come: every requirement of the version is in exactly one number. */
  LedRuns.Progress progress(UUID versionId) {
    int judged = 0;
    int waiting = 0;
    int undetermined = 0;
    int notApplicable = 0;
    List<String> forPerson = new ArrayList<>();
    List<Progress> all = store.validation(versionId);
    for (Progress p : all) {
      if ("not_applicable".equals(p.applicability())) {
        notApplicable++;
      } else if (!APPLIES.contains(p.applicability())) {
        undetermined++;
      } else if (decided(p) || p.judged()) {
        judged++;
      } else if (p.handled() || p.tries() >= TRIES) {
        forPerson.add(p.requirementId());
      } else {
        waiting++;
      }
    }
    return new LedRuns.Progress(
        all.size(), judged, forPerson.size(), waiting, undetermined, notApplicable, forPerson);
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
