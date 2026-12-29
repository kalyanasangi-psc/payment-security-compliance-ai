package com.psc.core.transition.internal.guard;

import com.psc.core.transition.RequirementStatuses.Counts;
import java.util.ArrayList;
import java.util.List;

/**
 * G12: an assessment version completes only when coverage is complete, applicability is resolved
 * (no undetermined, conditional or pending not-applicable), no review is pending, the pinned pack
 * version is not under advisory or withdrawn, and no Satisfied requirement has a blocked or undone
 * test (FR-ASM-07, FR-PACK-10). Returns every blocking condition.
 */
public final class G12CompletionBlockers {

  private G12CompletionBlockers() {}

  public static List<Violation> check(Counts counts, int liveReviewTasks, boolean packDefective) {
    List<Violation> blockers = new ArrayList<>();
    if (counts.total() == 0) {
      blockers.add(
          new Violation("GUARDRAIL_G12_NO_REQUIREMENTS", "The version has no requirements"));
    }
    if (counts.undetermined() > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_APPLICABILITY_UNDETERMINED",
              counts.undetermined() + " requirement(s) have undetermined applicability"));
    }
    if (counts.pendingNotApplicable() > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_NOT_APPLICABLE_PENDING",
              counts.pendingNotApplicable() + " not-applicable decision(s) await approval"));
    }
    if (counts.conditionallyApplicable() > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_CONDITIONAL_APPLICABILITY",
              counts.conditionallyApplicable() + " requirement(s) are conditionally applicable"));
    }
    if (counts.unassessed() > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_COVERAGE_INCOMPLETE",
              counts.unassessed() + " requirement(s) have no finding yet"));
    }
    if (liveReviewTasks > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_REVIEWS_PENDING", liveReviewTasks + " review task(s) are pending"));
    }
    if (packDefective) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_PACK_ADVISORY",
              "The pinned pack version is under advisory or withdrawn"));
    }
    if (counts.satisfiedWithBlockedTest() > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_BLOCKED_TEST_SATISFIED",
              "A Satisfied requirement has a blocked test"));
    }
    if (counts.satisfiedWithoutTest() > 0) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_TEST_NOT_DONE",
              counts.satisfiedWithoutTest()
                  + " Satisfied requirement(s) need a test not done yet"));
    }
    return blockers;
  }
}
