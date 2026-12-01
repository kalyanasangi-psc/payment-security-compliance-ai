package com.psc.core.transition.internal.guard;

import com.psc.core.review.ReviewKind;

/**
 * One guard's effect on a proposal.
 *
 * @param target the value written instead (DOWNGRADE, ESCALATE); null for REJECT
 * @param review the review task an ESCALATE raises; null otherwise
 */
public record GuardResult(Effect effect, String target, ReviewKind review, Violation violation) {

  /** What a failed guard does (LLD section 3.1). */
  public enum Effect {
    REJECT,
    DOWNGRADE,
    ESCALATE
  }

  public static GuardResult reject(String code, String message) {
    return new GuardResult(Effect.REJECT, null, null, new Violation(code, message));
  }

  public static GuardResult downgrade(String target, String code, String message) {
    return new GuardResult(Effect.DOWNGRADE, target, null, new Violation(code, message));
  }

  public static GuardResult escalate(
      String target, ReviewKind review, String code, String message) {
    return new GuardResult(Effect.ESCALATE, target, review, new Violation(code, message));
  }
}
