package com.psc.core.transition.internal.guard;

import java.util.List;
import java.util.UUID;

/**
 * A pack sufficiency rule evaluated with the pinned runtime (G2) and its declared bar (G3).
 *
 * @param evaluationId recorded evaluation, or null when no evidence facts existed to evaluate
 * @param outcome the rule's outcome when evaluated, otherwise null
 * @param minTrustLevel the rule's {@code sufficiency.minTrustLevel}, or null
 * @param requiredProcedureTypes the rule's {@code sufficiency.requiredProcedureTypes}
 * @param shortfall why the recorded answers do not meet the rule's bar, or null (ADR-0025 amendment
 *     2)
 */
public record RuleOutcome(
    String ruleId,
    UUID evaluationId,
    String outcome,
    String minTrustLevel,
    List<String> requiredProcedureTypes,
    Violation shortfall) {

  public RuleOutcome {
    requiredProcedureTypes = List.copyOf(requiredProcedureTypes);
  }

  public RuleOutcome(
      String ruleId,
      UUID evaluationId,
      String outcome,
      String minTrustLevel,
      List<String> requiredProcedureTypes) {
    this(ruleId, evaluationId, outcome, minTrustLevel, requiredProcedureTypes, null);
  }
}
