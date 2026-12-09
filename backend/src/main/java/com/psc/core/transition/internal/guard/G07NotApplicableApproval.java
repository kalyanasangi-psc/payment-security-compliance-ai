package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.APPLICABILITY;

import com.psc.core.review.ReviewKind;
import java.util.Optional;

/**
 * G7: not_applicable needs a justification and a granted approval. A proposal is escalated to
 * {@code not_applicable_pending_approval}; only an approved review sets {@code not_applicable}. A
 * pending or granted N/A cannot be changed by a proposal (FR-REV-03c).
 */
public final class G07NotApplicableApproval implements Guard {

  static final int MIN_JUSTIFICATION = 20;

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (p.dimension() != APPLICABILITY) {
      return Optional.empty();
    }
    String current = c.current().applicability();
    if (p.source() != Source.REVIEW
        && ("not_applicable_pending_approval".equals(current)
            || "not_applicable".equals(current))) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G7_APPROVAL_IN_FORCE",
              "A pending or granted not-applicable decision is changed only by its review"));
    }
    if ("not_applicable_pending_approval".equals(p.value())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G7_CORE_ONLY_VALUE", "Pending approval is set only by the guardrail"));
    }
    if (!"not_applicable".equals(p.value())) {
      return Optional.empty();
    }
    if (p.rationale().strip().length() < MIN_JUSTIFICATION) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G7_JUSTIFICATION_REQUIRED",
              "Not applicable needs a written justification"));
    }
    if (p.source() == Source.REVIEW && p.approvedByReview()) {
      return Optional.empty();
    }
    return Optional.of(
        GuardResult.escalate(
            "not_applicable_pending_approval",
            ReviewKind.NOT_APPLICABLE_APPROVAL,
            "GUARDRAIL_G7_APPROVAL_REQUIRED",
            "Not applicable needs approval"));
  }
}
