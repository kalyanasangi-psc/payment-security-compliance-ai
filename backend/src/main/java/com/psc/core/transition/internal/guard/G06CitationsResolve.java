package com.psc.core.transition.internal.guard;

import java.util.Optional;

/**
 * G6: an AI-proposed status must cite requirements, and every citation must resolve to the pinned
 * catalogue.
 */
public final class G06CitationsResolve implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    if (c.proposal().source() != Source.AI) {
      return Optional.empty();
    }
    if (c.proposal().citations().isEmpty() || !c.unresolvedCitations().isEmpty()) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G6_CITATION_UNRESOLVED",
              "AI rationale citations must resolve to the pinned catalogue"));
    }
    return Optional.empty();
  }
}
