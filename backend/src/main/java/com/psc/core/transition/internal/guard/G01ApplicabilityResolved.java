package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.FINDING;

import java.util.Optional;
import java.util.Set;

/**
 * G1: a finding of satisfied or not_satisfied needs resolved applicability (applicable or
 * conditionally applicable); a finding of not_applicable needs approved non-applicability.
 */
public final class G01ApplicabilityResolved implements Guard {

  private static final Set<String> RESOLVED = Set.of("applicable", "conditionally_applicable");

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if ((p.is(FINDING, "satisfied") || p.is(FINDING, "not_satisfied"))
        && !RESOLVED.contains(c.current().applicability())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G1_APPLICABILITY_UNRESOLVED",
              "Applicability must be applicable or conditionally applicable first"));
    }
    if (p.is(FINDING, "not_applicable") && !"not_applicable".equals(c.current().applicability())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G1_NOT_APPLICABLE_UNAPPROVED",
              "A not_applicable finding needs approved non-applicability"));
    }
    return Optional.empty();
  }
}
