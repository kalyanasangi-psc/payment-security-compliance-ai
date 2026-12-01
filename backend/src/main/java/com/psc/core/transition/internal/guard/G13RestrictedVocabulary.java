package com.psc.core.transition.internal.guard;

import java.util.Optional;

/** G13: no certification or official-compliance claims in free text. */
public final class G13RestrictedVocabulary implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    return check(c.proposal().rationale(), c.vocabulary())
        .map(v -> GuardResult.reject(v.code(), v.message()));
  }

  /** Applies G13 to any free text (scope justifications, review rationales, comments). */
  public static Optional<Violation> check(String text, Vocabulary vocabulary) {
    if (vocabulary.restricted(text)) {
      return Optional.of(
          new Violation(
              "GUARDRAIL_G13_RESTRICTED_VOCABULARY",
              "Certification or official compliance claims are not allowed"));
    }
    return Optional.empty();
  }
}
