package com.psc.core.transition.internal.guard;

import com.psc.core.review.ReviewKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Runs the transition guards (LLD section 3.1) and combines their effects deterministically: any
 * REJECT rejects (every violation listed); otherwise the first DOWNGRADE in guard order applies;
 * otherwise the first ESCALATE; otherwise the proposal is allowed. A reviewer's approval is applied
 * exactly or not at all: on a review-sourced proposal a DOWNGRADE or ESCALATE is a REJECT.
 */
public final class GuardrailEngine {

  /** Engine result. */
  public record Verdict(
      Kind kind, String resultingValue, ReviewKind review, List<Violation> reasons) {

    public Verdict {
      reasons = List.copyOf(reasons);
    }

    /** Verdict kinds ({@code TransitionVerdict.verdict}). */
    public enum Kind {
      ALLOWED,
      DOWNGRADED,
      ESCALATED,
      REJECTED;

      public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
      }
    }
  }

  /** Guards in the order their downgrades and escalations take precedence. */
  private final List<Guard> guards;

  public GuardrailEngine(List<Guard> guards) {
    this.guards = List.copyOf(guards);
  }

  /**
   * The production guard set G1-G11, G13, G14, G16 (G9, G12, G15 run at their own entry points).
   */
  public static GuardrailEngine standard() {
    return new GuardrailEngine(
        List.of(
            new G01ApplicabilityResolved(),
            new G06CitationsResolve(),
            new G07NotApplicableApproval(),
            new G08MissingEvidenceIsNotAConclusion(),
            new G10BlockedTestNotCompleted(),
            new G13RestrictedVocabulary(),
            new G14CoreRecordedTesting(),
            new G02SufficiencyRulePassed(),
            new G03TrustAndProcedures(),
            new G04NoDeclarationOnlyBasis(),
            new G05CriticalVerification(),
            new G11RemediationClosure(),
            new G16AiConclusionNeedsReview()));
  }

  public Verdict evaluate(GuardContext context) {
    List<GuardResult> results = new ArrayList<>();
    for (Guard guard : guards) {
      guard.check(context).ifPresent(results::add);
    }
    List<Violation> rejections =
        results.stream()
            .filter(r -> r.effect() == GuardResult.Effect.REJECT)
            .map(GuardResult::violation)
            .toList();
    if (!rejections.isEmpty()) {
      return new Verdict(Verdict.Kind.REJECTED, null, null, rejections);
    }
    if (context.proposal().source() == Source.REVIEW && !results.isEmpty()) {
      return new Verdict(
          Verdict.Kind.REJECTED, null, null, results.stream().map(GuardResult::violation).toList());
    }
    Optional<GuardResult> downgrade =
        results.stream().filter(r -> r.effect() == GuardResult.Effect.DOWNGRADE).findFirst();
    if (downgrade.isPresent()) {
      List<Violation> reasons =
          results.stream()
              .filter(r -> r.effect() != GuardResult.Effect.REJECT)
              .map(GuardResult::violation)
              .toList();
      return new Verdict(Verdict.Kind.DOWNGRADED, downgrade.get().target(), null, reasons);
    }
    Optional<GuardResult> escalate =
        results.stream().filter(r -> r.effect() == GuardResult.Effect.ESCALATE).findFirst();
    if (escalate.isPresent()) {
      return new Verdict(
          Verdict.Kind.ESCALATED,
          escalate.get().target(),
          escalate.get().review(),
          List.of(escalate.get().violation()));
    }
    return new Verdict(Verdict.Kind.ALLOWED, context.proposal().value(), null, List.of());
  }
}
