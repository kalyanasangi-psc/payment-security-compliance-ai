package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.REMEDIATION;

import com.psc.core.review.ReviewKind;
import java.util.Optional;

/**
 * G11: remediation closure needs validated closure evidence and a reviewer. A proposal is submitted
 * for review; the reviewer's approval closes it only when the closure evidence is validated.
 */
public final class G11RemediationClosure implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (p.dimension() == REMEDIATION
        && "closure_submitted".equals(p.value())
        && p.source() != Source.CORE) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G11_CORE_ONLY_VALUE", "Closure submission is set only by the guardrail"));
    }
    if (!p.is(REMEDIATION, "closed")) {
      return Optional.empty();
    }
    if (p.source() == Source.REVIEW && p.approvedByReview()) {
      return c.closureValidated()
          ? Optional.empty()
          : Optional.of(
              GuardResult.reject(
                  "GUARDRAIL_G11_CLOSURE_EVIDENCE_NOT_VALIDATED",
                  "Closure evidence must be validated before closure"));
    }
    return Optional.of(
        GuardResult.escalate(
            "closure_submitted",
            ReviewKind.REMEDIATION_CLOSURE,
            "GUARDRAIL_G11_REVIEW_REQUIRED",
            "Remediation closure needs a reviewer"));
  }
}
