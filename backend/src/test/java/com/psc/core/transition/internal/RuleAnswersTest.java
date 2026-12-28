package com.psc.core.transition.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.transition.EvidenceFacts.EvidenceBasis;
import com.psc.core.transition.EvidenceFacts.Reading;
import com.psc.core.transition.internal.guard.Violation;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

/** The stricter of the rule's age and the definition's validity counts (security review M3). */
class RuleAnswersTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 28);

  @ParameterizedTest
  @CsvSource({
    "90, 365, 90, true",
    "90, 365, 91, false",
    "365, 90, 91, false",
    "0, 90, 90, true",
    "0, 90, 91, false",
    "90, 0, 91, false",
    "0, 0, 1, false"
  })
  void theStricterAgeCounts(int rule, int definition, int age, boolean enough) {
    String max = rule == 0 ? "" : ", \"maxEvidenceAgeDays\": " + rule;
    var body =
        JSON.readTree(
            "{\"inputFacts\": [\"evidence.k.done\"], \"sufficiency\": {\"minTrustLevel\":"
                + " \"T2_manual_upload\", \"requiredProcedureTypes\": [\"document_review\"]"
                + max
                + "}}");
    UUID evidence = UUID.randomUUID();
    var answers = JSON.createObjectNode().put("done", true);
    EvidenceBasis basis =
        new EvidenceBasis(
            JSON.createObjectNode().set("k", answers),
            "T2_manual_upload",
            Set.of("document_review"),
            false,
            false,
            Set.of(evidence),
            Set.of(),
            List.of(
                new Reading(
                    evidence,
                    "T2_manual_upload",
                    Set.of("document_review"),
                    TODAY.minusDays(age),
                    TODAY.atStartOfDay().atOffset(java.time.ZoneOffset.UTC),
                    "k",
                    answers)));
    assertThat(
            RuleAnswers.select(JSON, basis, body, Map.of("k", definition), List.of(evidence), TODAY)
                .shortfall()
                .map(Violation::code)
                .orElse("enough"))
        .isEqualTo(enough ? "enough" : "GUARDRAIL_G2_EVIDENCE_TOO_OLD");
  }
}
