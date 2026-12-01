package com.psc.core.transition.internal.guard;

import java.util.Optional;

/**
 * G9: a scope exclusion is not justified by encryption, tokenization or segmentation alone. A
 * justification that mentions such a technique must also state an independent basis (for example
 * that the component does not store, process or transmit the data and cannot affect its security).
 * Deterministic heuristic over the versioned vocabulary; the term lists need expert review.
 */
public final class G09ScopeExclusionBasis {

  private G09ScopeExclusionBasis() {}

  public static Optional<Violation> check(String decision, String justification, Vocabulary v) {
    if (!"out".equals(decision)) {
      return Optional.empty();
    }
    if (v.mentionsScopeReduction(justification) && !v.hasIndependentScopeBasis(justification)) {
      return Optional.of(
          new Violation(
              "GUARDRAIL_G9_EXCLUSION_BY_SCOPE_REDUCTION_ONLY",
              "Encryption, tokenization or segmentation alone does not justify exclusion"));
    }
    return Optional.empty();
  }
}
