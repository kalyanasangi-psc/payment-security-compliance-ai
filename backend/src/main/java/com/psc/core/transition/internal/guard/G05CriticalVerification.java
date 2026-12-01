package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.FINDING;

import com.psc.core.review.ReviewKind;
import java.util.Optional;

/** G5: a critical requirement is Satisfied only with an independent verification record. */
public final class G05CriticalVerification implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    if (c.proposal().is(FINDING, "satisfied")
        && c.current().critical()
        && c.verification().isEmpty()) {
      return Optional.of(
          GuardResult.escalate(
              "assessor_review_required",
              ReviewKind.VERIFICATION_ESCALATION,
              "GUARDRAIL_G5_VERIFICATION_REQUIRED",
              "Critical requirement needs independent verification"));
    }
    return Optional.empty();
  }
}
