package com.psc.core.transition.internal.guard;

import java.util.Optional;

/**
 * G3: the evidence meets each sufficiency rule's minimum trust level and covers its required
 * procedure types (ADR-0025 §3).
 */
public final class G03TrustAndProcedures implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (!Evidence.claimsSufficiency(p) || c.evidence().isEmpty()) {
      return Optional.empty();
    }
    var basis = c.evidence().get();
    int trust = Evidence.trust(basis.maxTrustLevel());
    for (RuleOutcome rule : c.sufficiencyRules()) {
      if (rule.minTrustLevel() == null || trust < Evidence.trust(rule.minTrustLevel())) {
        return Optional.of(
            GuardResult.downgrade(
                Evidence.insufficient(p),
                "GUARDRAIL_G3_TRUST_TOO_LOW",
                "Evidence is below the minimum trust level of a sufficiency rule"));
      }
      if (!basis.procedureTypes().containsAll(rule.requiredProcedureTypes())) {
        return Optional.of(
            GuardResult.downgrade(
                Evidence.insufficient(p),
                "GUARDRAIL_G3_PROCEDURES_MISSING",
                "Evidence does not cover the required procedure types"));
      }
    }
    return Optional.empty();
  }
}
