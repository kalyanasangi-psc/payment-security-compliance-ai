package com.psc.core.findings;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The seven classes of FR-GAP-01, and what is no gap. */
class GapClassTest {

  @ParameterizedTest
  @CsvSource({
    "applicable, not_satisfied, not_validated, true, confirmed_control_failure",
    "applicable, not_satisfied, not_validated, false, potential_weakness",
    "applicable, conflicting_evidence, not_validated, false, conflicting_evidence",
    "applicable, assessment_in_progress, conflicting, false, conflicting_evidence",
    "applicable, missing_evidence, not_validated, true, missing_evidence",
    "applicable, insufficient_evidence, insufficient, false, missing_evidence",
    "applicable, blocked, not_validated, false, insufficient_testing",
    "undetermined, not_assessed, not_validated, false, unresolved_applicability",
    "not_applicable_pending_approval, satisfied, sufficient, false, unresolved_applicability",
    "conditionally_applicable, missing_evidence, missing, false, unresolved_applicability",
    "applicable, not_assessed, not_validated, false, unassessed_requirement",
    "applicable, assessor_review_required, sufficient, false, unassessed_requirement",
    "applicable, undetermined, not_validated, false, unassessed_requirement",
    "applicable, a_value_of_the_future, not_validated, false, unassessed_requirement",
    "applicable, satisfied, sufficient, false, none",
    "not_applicable, not_applicable, not_validated, true, none",
    "not_applicable, not_assessed, not_validated, false, none",
  })
  void eachStatusHasItsClass(
      String applicability, String finding, String validation, boolean accepted, String expected) {
    Map<String, Object> status = new HashMap<>();
    status.put("applicability", applicability);
    status.put("finding", finding);
    status.put("evidenceValidation", validation);
    if (accepted) {
      status.put("humanAcceptance", Map.of());
    }
    assertThat(GapClass.of(status).map(GapClass::code).orElse("none")).isEqualTo(expected);
  }
}
