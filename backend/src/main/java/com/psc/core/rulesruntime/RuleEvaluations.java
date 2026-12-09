package com.psc.core.rulesruntime;

import com.psc.pack.rules.RuleResult;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Public API of the rules runtime module. */
public interface RuleEvaluations {

  /** A recorded evaluation. */
  record Evaluation(
      UUID evaluationId, UUID ruleVersionId, String runtimeVersion, RuleResult result) {}

  /**
   * Evaluates an installed rule version on {@code facts} with the exact pinned runtime version and
   * records the evaluation in the active tenant (inside the caller's transaction).
   */
  Evaluation evaluate(UUID ruleVersionId, String pinnedRuntimeVersion, JsonNode facts);

  /**
   * Evaluates like {@link #evaluate} but records nothing: for reads that must not change state (the
   * agent tool {@code validate_compliance_rule}, increment 1.6a).
   */
  RuleResult preview(UUID ruleVersionId, String pinnedRuntimeVersion, JsonNode facts);
}
