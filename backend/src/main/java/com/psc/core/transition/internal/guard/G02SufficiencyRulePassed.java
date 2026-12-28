package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.FINDING;

import java.util.Optional;

/**
 * G2: Satisfied (and validation Sufficient) needs every pack sufficiency rule for the requirement
 * to evaluate to {@code sufficient} with the pinned runtime, on existing evidence. No rule, no
 * evidence or a rule that is not evaluable all downgrade (fail closed). Evidence without recorded
 * facts (an empty fact namespace) is not evaluable either, so a rule that happens to hold on {@code
 * {}} cannot yield Sufficient. Answers that are too old, contradict each other or come from
 * evidence that is not cited downgrade as well (ADR-0025 amendment 2). The proposal must cite
 * evidence, and only evidence of the requirement's basis (review 1.5b M2, M3).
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
    var basis = c.evidence().get();
    if (basis.facts() == null || !basis.facts().isObject() || basis.facts().isEmpty()) {
      return Optional.of(
          GuardResult.downgrade(
              to,
              "GUARDRAIL_G2_NO_EVIDENCE_FACTS",
              "No facts have been extracted from the evidence; sufficiency is not evaluable"));
    }
    if (!Evidence.citesBasis(p, basis)) {
      return Optional.of(
          GuardResult.downgrade(
              to,
              "GUARDRAIL_G2_EVIDENCE_NOT_CITED",
              "A sufficiency claim must cite evidence that supports this requirement"));
    }
    if (c.sufficiencyRules().isEmpty()) {
      return Optional.of(
          GuardResult.downgrade(
              to,
              "GUARDRAIL_G2_NO_SUFFICIENCY_RULE",
              "The pinned pack has no sufficiency rule for the requirement"));
    }
    for (RuleOutcome rule : c.sufficiencyRules()) {
      if (rule.shortfall() != null) {
        return Optional.of(
            GuardResult.downgrade(to, rule.shortfall().code(), rule.shortfall().message()));
      }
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
    return Optional.empty();
  }
}
