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
 */
public record RuleOutcome(
    String ruleId,
    UUID evaluationId,
    String outcome,
    String minTrustLevel,
    List<String> requiredProcedureTypes) {

  public RuleOutcome {
    requiredProcedureTypes = List.copyOf(requiredProcedureTypes);
  }
}
