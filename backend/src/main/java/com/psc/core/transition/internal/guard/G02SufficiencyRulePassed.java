package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.EVIDENCE_VALIDATION;
import static com.psc.core.transition.Dimension.FINDING;

import java.util.Optional;

/**
 * G2: Satisfied (and validation Sufficient) needs every pack sufficiency rule for the requirement
 * to evaluate to {@code sufficient} with the pinned runtime, on existing evidence. No rule, no
 * evidence or a rule that is not evaluable all downgrade (fail closed).
 */
public final class G02SufficiencyRulePassed implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (!Evidence.claimsSufficiency(p)) {
      return Optional.empty();
    }
    String to = Evidence.insufficient(p);
    if (c.evidence().isEmpty()) {
      return Optional.of(
          GuardResult.downgrade(
              to, "GUARDRAIL_G2_NO_EVIDENCE", "No validated evidence supports the requirement"));
    }
    if (c.sufficiencyRules().isEmpty()) {
      return Optional.of(
          GuardResult.downgrade(
              to,
              "GUARDRAIL_G2_NO_SUFFICIENCY_RULE",
              "The pinned pack has no sufficiency rule for the requirement"));
    }
    boolean allSufficient =
        c.sufficiencyRules().stream().allMatch(r -> "sufficient".equals(r.outcome()));
    if (!allSufficient) {
      return Optional.of(
          GuardResult.downgrade(
              to,
              "GUARDRAIL_G2_SUFFICIENCY_NOT_MET",
              "A sufficiency rule did not evaluate to sufficient with the pinned runtime"));
    }
    if (p.is(FINDING, "satisfied") && !"sufficient".equals(c.current().evidenceValidation())) {
      return Optional.of(
          GuardResult.downgrade(
              to,
              "GUARDRAIL_G2_VALIDATION_NOT_SUFFICIENT",
              "Evidence validation must be sufficient before a Satisfied finding"));
    }
    if (p.dimension() == EVIDENCE_VALIDATION && p.evidenceIds().isEmpty()) {
      return Optional.of(
          GuardResult.downgrade(
              to, "GUARDRAIL_G2_NO_EVIDENCE", "A sufficiency claim must cite the evidence"));
    }
    return Optional.empty();
  }
}
