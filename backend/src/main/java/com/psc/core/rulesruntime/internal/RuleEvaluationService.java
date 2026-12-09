package com.psc.core.rulesruntime.internal;

import com.psc.core.rulesruntime.RuleEvaluations;
import com.psc.core.rulesruntime.internal.persistence.RuleStore;
import com.psc.pack.json.CanonicalJson;
import com.psc.pack.json.Json;
import com.psc.pack.rules.Facts;
import com.psc.pack.rules.RuleResult;
import com.psc.pack.rules.RulesRuntime;
import java.util.Locale;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/** Evaluates installed rules with a pinned runtime and records the evaluation (FR-RULE-05/06). */
@Service
class RuleEvaluationService implements RuleEvaluations {

  private final RuleStore store;

  RuleEvaluationService(RuleStore store) {
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Evaluation evaluate(UUID ruleVersionId, String pinnedRuntimeVersion, JsonNode facts) {
    String inputs = CanonicalJson.sha256Hex(Json.MAPPER, facts);
    RuleResult result = run(ruleVersionId, pinnedRuntimeVersion, facts);
    UUID id =
        store.insertEvaluation(
            ruleVersionId,
            pinnedRuntimeVersion,
            inputs,
            result.status().name().toLowerCase(Locale.ROOT),
            result.outcome(),
            result.reason());
    return new Evaluation(id, ruleVersionId, pinnedRuntimeVersion, result);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public RuleResult preview(UUID ruleVersionId, String pinnedRuntimeVersion, JsonNode facts) {
    return run(ruleVersionId, pinnedRuntimeVersion, facts);
  }

  private RuleResult run(UUID ruleVersionId, String pinnedRuntimeVersion, JsonNode facts) {
    String[] digests =
        store
            .runtimeDigests(pinnedRuntimeVersion)
            .orElseThrow(() ->
                new IllegalArgumentException(
                    "rules runtime version not registered: " + pinnedRuntimeVersion));
    RulesRuntime runtime = RulesRuntime.forVersion(pinnedRuntimeVersion);
    if (!digests[0].equals(runtime.libraryDigest())
        || !digests[1].equals(runtime.factSchemaDigest())) {
      // The pinned version would no longer behave as registered (review 1.4 L1).
      throw new IllegalStateException(
          "rules runtime " + pinnedRuntimeVersion + " differs from its registered digests");
    }
    JsonNode rule =
        Json.parse(
            store
                .ruleDefinition(ruleVersionId)
                .orElseThrow(() ->
                    new IllegalArgumentException(
                        "unknown, withdrawn or non-entitled rule version")));
    return runtime.evaluate(rule, Facts.fromJson(facts));
  }
}
