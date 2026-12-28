package com.psc.core.transition.internal;

import com.psc.core.transition.EvidenceFacts.EvidenceBasis;
import com.psc.core.transition.EvidenceFacts.Reading;
import com.psc.core.transition.internal.guard.TrustLevel;
import com.psc.core.transition.internal.guard.Violation;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Which recorded answers a sufficiency rule may use (ADR-0025 amendment 2): from evidence that is
 * young enough and trusted enough for this rule, checked in every way the rule asks for, without
 * contradiction, and cited by the proposal. Whatever is missing is a {@code shortfall}, which
 * downgrades the proposal (G2) whatever the rule itself says.
 */
record RuleAnswers(ObjectNode facts, Optional<Violation> shortfall) {

  /**
   * @param validityDays days that evidence stays valid, by fact key (evidence definitions of the
   *     pack)
   */
  static RuleAnswers select(
      JsonMapper json,
      EvidenceBasis basis,
      JsonNode rule,
      Map<String, Integer> validityDays,
      Collection<UUID> cited,
      LocalDate today) {
    if (basis.readings().isEmpty()) {
      // Nothing was recorded; G2 refuses an empty fact namespace itself.
      JsonNode facts = basis.facts();
      return new RuleAnswers(
          facts instanceof ObjectNode object ? object : json.createObjectNode(), Optional.empty());
    }
    List<String[]> wanted = new ArrayList<>();
    for (JsonNode path : rule.path("inputFacts")) {
      String[] parts = path.asString("").split("\\.");
      if (parts.length == 3 && "evidence".equals(parts[0])) {
        wanted.add(parts);
      }
    }
    JsonNode bar = rule.path("sufficiency");
    List<Reading> relevant =
        basis.readings().stream().filter(r -> wanted.stream().anyMatch(w -> has(r, w))).toList();
    if (relevant.isEmpty()) {
      return none(
          json,
          "GUARDRAIL_G2_NO_EVIDENCE_FACTS",
          "No facts have been recorded that the sufficiency rule asks for");
    }
    int maxAge = bar.path("maxEvidenceAgeDays").asInt(0);
    List<Reading> fresh =
        relevant.stream()
            .filter(r ->
                !r.evidenceDate()
                    .isBefore(today.minusDays(limit(maxAge, validityDays.get(r.factKey())))))
            .toList();
    if (fresh.isEmpty()) {
      return none(
          json, "GUARDRAIL_G2_EVIDENCE_TOO_OLD", "The evidence is older than the rule allows");
    }
    for (String[] path : wanted) {
      Set<JsonNode> values = new HashSet<>();
      fresh.stream().filter(r -> has(r, path)).forEach(r -> values.add(r.answers().get(path[2])));
      if (values.size() > 1) {
        return none(
            json,
            "GUARDRAIL_G2_ANSWERS_CONTRADICT",
            "Two pieces of evidence were recorded with contradicting answers");
      }
    }
    String minTrust = bar.path("minTrustLevel").asString("");
    List<Reading> trusted =
        fresh.stream().filter(r -> TrustLevel.atLeast(r.trustLevel(), minTrust)).toList();
    if (trusted.isEmpty()) {
      return none(
          json,
          "GUARDRAIL_G3_TRUST_TOO_LOW",
          "Evidence is below the minimum trust level of a sufficiency rule");
    }
    List<Reading> used = trusted.stream().filter(r -> cited.contains(r.evidenceId())).toList();
    if (used.isEmpty()) {
      return none(
          json,
          "GUARDRAIL_G2_EVIDENCE_NOT_CITED",
          "A sufficiency claim must cite the evidence whose answers it relies on");
    }
    ObjectNode facts = json.createObjectNode();
    Set<String> procedures = new HashSet<>();
    for (Reading r : used) {
      procedures.addAll(r.procedureTypes());
      for (String[] path : wanted) {
        if (has(r, path)) {
          facts.withObjectProperty(path[1]).set(path[2], r.answers().get(path[2]));
        }
      }
    }
    for (JsonNode required : bar.path("requiredProcedureTypes")) {
      if (!procedures.contains(required.asString(""))) {
        return new RuleAnswers(
            facts,
            Optional.of(
                new Violation(
                    "GUARDRAIL_G3_PROCEDURES_MISSING",
                    "Evidence does not cover the required procedure types")));
      }
    }
    return new RuleAnswers(facts, Optional.empty());
  }

  /** The stricter of the rule's age and the validity of the evidence definition. */
  private static int limit(int maxAge, Integer validity) {
    int definition = validity == null ? 0 : validity;
    return maxAge == 0 || definition == 0
        ? Math.max(maxAge, definition)
        : Math.min(maxAge, definition);
  }

  private static boolean has(Reading reading, String[] path) {
    return reading.factKey().equals(path[1]) && reading.answers().has(path[2]);
  }

  private static RuleAnswers none(JsonMapper json, String code, String message) {
    return new RuleAnswers(json.createObjectNode(), Optional.of(new Violation(code, message)));
  }
}
