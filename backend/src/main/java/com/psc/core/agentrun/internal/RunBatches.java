package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.LedRuns;
import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.agentrun.internal.persistence.RunBatchStore.Progress;
import com.psc.core.shared.web.ApiException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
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

  /** One requirement takes at most 4 calls of a planning run. */
  static final int PLANNING = 40;

  /** What so many runs did not finish is left to a person. */
  static final int TRIES = 2;

  private static final Set<String> CONCLUDED = Set.of("satisfied", "not_satisfied");

  /** Values of a finding that are no result. */
  private static final Set<String> OPEN =
      Set.of(
          "not_assessed",
          "assessment_in_progress",
          "undetermined",
          "blocked",
          "specialist_review_required",
          "assessor_review_required");

  /** Sources of a proposal that are people. */
  private static final Set<String> PEOPLE = Set.of("human", "review");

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
        // What is accepted is not assessed again, in a small standard neither.
        yield open.size() == all.size() && all.size() <= VALIDATION
            ? List.of()
            : part(open, VALIDATION);
      }
      // Here the run itself leaves out what is decided.
      case SCOPING_APPLICABILITY -> {
        List<Progress> open =
            store.scoping(versionId).stream()
                .filter(p -> "undetermined".equals(p.applicability()))
                .toList();
        yield open.size() <= SCOPING ? List.of() : part(open, SCOPING);
      }
      case PLANNING_COLLECTION -> {
        List<Progress> all =
            store.planning(versionId).stream().filter(RunBatches::mayApply).toList();
        yield all.size() <= PLANNING ? List.of() : part(all, PLANNING);
      }
      default -> List.of();
    };
  }

  /** What is due in an assessment Core leads, as the next part; empty when nothing is. */
  List<String> due(Graph graph, UUID versionId) {
    return switch (graph) {
      case SCOPING_APPLICABILITY ->
          due(store.scoping(versionId), p -> "undetermined".equals(p.applicability()), SCOPING);
      case PLANNING_COLLECTION -> due(store.planning(versionId), RunBatches::mayApply, PLANNING);
      default -> due(store.validation(versionId), RunBatches::toJudge, VALIDATION);
    };
  }

  /** As in the plan of tests: what is undecided stays needed until a person decides. */
  private static boolean mayApply(Progress p) {
    return !"not_applicable".equals(p.applicability());
  }

  private static List<String> due(List<Progress> all, Predicate<Progress> wanted, int atMost) {
    return all.stream()
        .filter(wanted)
        .filter(p -> !p.handled() && p.tries() < TRIES)
        .limit(atMost)
        .map(Progress::requirementId)
        .toList();
  }

  private static boolean toJudge(Progress p) {
    return APPLIES.contains(p.applicability()) && !decided(p);
  }

  /**
   * A person gave the result that stands. A conclusion of the AI waits for an assessor, so one that
   * stands is a person's too.
   */
  private static boolean decided(Progress p) {
    return "accepted".equals(p.approval())
        || CONCLUDED.contains(p.finding())
        || (PEOPLE.contains(p.saidBy()) && !OPEN.contains(p.finding()));
  }

  /** How far the judgement has come: every requirement of the version is in exactly one number. */
  LedRuns.Progress progress(UUID versionId) {
    int judged = 0;
    int waiting = 0;
    int undetermined = 0;
    int notApplicable = 0;
    List<LedRuns.ForPerson> forPerson = new ArrayList<>();
    List<Progress> all = store.validation(versionId);
    for (Progress p : all) {
      if ("not_applicable".equals(p.applicability())) {
        notApplicable++;
      } else if (!APPLIES.contains(p.applicability())) {
        undetermined++;
      } else if (decided(p)
          || (p.judged()
              && "ai".equals(p.saidBy())
              && !OPEN.contains(p.said())
              && !p.rejected())) {
        judged++;
      } else if (p.handled() || p.tries() >= TRIES || PEOPLE.contains(p.saidBy())) {
        String reason =
            p.rejected()
                ? "rejected"
                : PEOPLE.contains(p.saidBy())
                    ? "person_open"
                    : p.handled() ? "ai_asked" : "not_finished";
        forPerson.add(new LedRuns.ForPerson(p.requirementId(), reason));
      } else {
        waiting++;
      }
    }
    List<String> withoutOpinion =
        new ArrayList<>(store.withoutOpinion(versionId, Integer.MAX_VALUE));
    withoutOpinion.removeAll(store.withoutOpinion(versionId, TRIES));
    return new LedRuns.Progress(
        all.size(),
        judged,
        forPerson.size(),
        waiting,
        undetermined,
        notApplicable,
        forPerson,
        withoutOpinion);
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
