package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.FINDING;

import com.psc.core.review.ReviewKind;
import java.util.Optional;
import java.util.Set;

/**
 * G16 (increment 1.6a): an AI-sourced conclusion is never a finding on its own. A finding the AI
 * proposes as satisfied, not satisfied or not applicable that every other guard allows is escalated
 * to {@code assessor_review_required} with a finding-acceptance review; only an approval by an
 * eligible, unconflicted assessor (G15) applies the proposed value (CLAUDE.md §5: AI conclusions
 * need review). Runs after the other guards, so their rejections, downgrades and escalations take
 * precedence.
 */
public final class G16AiConclusionNeedsReview implements Guard {

  static final Set<String> CONCLUSIONS = Set.of("satisfied", "not_satisfied", "not_applicable");

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (p.source() != Source.AI || p.dimension() != FINDING || !CONCLUSIONS.contains(p.value())) {
      return Optional.empty();
    }
    return Optional.of(
        GuardResult.escalate(
            "assessor_review_required",
            ReviewKind.FINDING_ACCEPTANCE,
            "GUARDRAIL_G16_AI_CONCLUSION_REVIEW",
            "An AI-proposed conclusion needs an assessor's review"));
  }
}
