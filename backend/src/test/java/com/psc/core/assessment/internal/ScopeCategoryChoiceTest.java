package com.psc.core.assessment.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.assessment.AssessmentFacts;
import com.psc.core.packregistry.PackCatalogue.ScopeCategory;
import com.psc.core.transition.ScopeCategoryChoice;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The category of a scope decision: fixed order, refused when the pack leaves it open. */
class ScopeCategoryChoiceTest {

  private static ScopeCategory category(
      String id, String decision, boolean exact, boolean byDefault) {
    return new ScopeCategory(id, id, decision, exact, byDefault);
  }

  private static final ScopeCategory CORE = category("core", "in", true, false);
  private static final ScopeCategory NEAR = category("near", "in", true, false);
  private static final ScopeCategory NEAR_DEFAULT = category("near", "in", true, true);
  private static final ScopeCategory UNCLEAR = category("unclear", "in", false, false);
  private static final ScopeCategory OUTSIDE = category("outside", "out", true, false);
  private static final ScopeCategory ELSEWHERE = category("elsewhere", "out", true, false);

  private static String ai(String decision, ScopeCategory... declared) {
    ScopeCategoryChoice choice = ScopeCategoryChoice.ofAi(List.of(declared), decision);
    return choice.refusal() == null ? choice.category() : choice.refusal();
  }

  private static String person(String chosen, String decision, ScopeCategory... declared) {
    ScopeCategoryChoice choice = ScopeCategoryChoice.ofPerson(List.of(declared), chosen, decision);
    return choice.refusal() == null ? choice.category() : choice.refusal();
  }

  @Test
  void theAiGetsTheDefaultOrTheOnlyFittingOneOrNothing() {
    assertThat(ai("in")).isNull();
    assertThat(ai("out")).isNull();
    assertThat(ai("in", CORE, NEAR_DEFAULT, UNCLEAR)).isEqualTo("near");
    assertThat(ai("in", CORE, UNCLEAR)).isEqualTo("core");
    assertThat(ai("out", CORE, OUTSIDE)).isEqualTo("outside");
  }

  @Test
  void theAiIsRefusedWhereThePackLeavesItOpen() {
    assertThat(ai("in", CORE, NEAR)).isEqualTo("SCOPE_CATEGORY_NO_DEFAULT");
    assertThat(ai("in", UNCLEAR)).isEqualTo("SCOPE_CATEGORY_NO_DEFAULT");
    assertThat(ai("out", OUTSIDE, ELSEWHERE)).isEqualTo("SCOPE_CATEGORY_NO_DEFAULT");
    // What needs investigation never becomes the category of an exclusion.
    assertThat(ai("out", CORE, UNCLEAR)).isEqualTo("SCOPE_CATEGORY_NO_DEFAULT");
  }

  @Test
  void aPersonChoosesOneThatFitsAndNoneOnlyWhereThereIsNone() {
    assertThat(person("core", "in", CORE, OUTSIDE)).isEqualTo("core");
    assertThat(person("unclear", "in", CORE, UNCLEAR)).isEqualTo("unclear");
    assertThat(person("outside", "out", CORE, OUTSIDE)).isEqualTo("outside");
    assertThat(person(null, "in")).isNull();
    assertThat(person(null, "out", CORE, UNCLEAR)).isNull();
    assertThat(person(null, "out", CORE, OUTSIDE)).isEqualTo("SCOPE_CATEGORY_REQUIRED");
    assertThat(person("unclear", "out", CORE, UNCLEAR)).isEqualTo("SCOPE_CATEGORY_DECISION");
    assertThat(person("outside", "in", CORE, OUTSIDE)).isEqualTo("SCOPE_CATEGORY_DECISION");
    assertThat(person("cde", "in", CORE)).isEqualTo("SCOPE_CATEGORY_UNKNOWN");
    assertThat(person("core", "in")).isEqualTo("SCOPE_CATEGORY_UNKNOWN");
  }

  @Test
  void oneThatAnEarlierPackListsTwiceIsNotUsed() {
    ScopeCategory twice = category("core", "out", true, true);
    assertThat(ScopeCategoryChoice.usable(List.of(CORE, NEAR, twice))).containsExactly(NEAR);
    assertThat(person("core", "in", CORE, twice)).isEqualTo("SCOPE_CATEGORY_UNKNOWN");
    assertThat(person("core", "out", CORE, twice)).isEqualTo("SCOPE_CATEGORY_UNKNOWN");
    assertThat(person(null, "out", CORE, twice)).isNull();
    assertThat(ai("in", CORE, twice)).isEqualTo("SCOPE_CATEGORY_NO_DEFAULT");
    assertThat(ai("out", CORE, twice)).isEqualTo("SCOPE_CATEGORY_NO_DEFAULT");
  }

  @Test
  void aLabelComesFromThePackThenFromTheClosedListThenIsTheIdentifier() {
    Map<String, String> pack = Map.of("cde", "Of the pack");
    assertThat(ScopeCategoryLabels.of("cde", true, pack)).isEqualTo("Of the pack");
    assertThat(ScopeCategoryLabels.of("cde", false, pack)).isEqualTo("Cardholder data environment");
    assertThat(ScopeCategoryLabels.of("cde", true, Map.of())).isEqualTo("cde");
    assertThat(ScopeCategoryLabels.of("core", true, Map.of())).isEqualTo("core");
    assertThat(ScopeCategoryLabels.of(null, true, Map.of("core", "Core system"))).isNull();
  }

  @Test
  void theFingerprintOfAnEarlierScopeDecisionKeepsItsForm() {
    assertThat(fingerprint(false))
        .isEqualTo(
            "ScopeDecision[componentRef=a-vault, category=other, decision=in,"
                + " justification=Written earlier, approvalState=not_required, source=human]");
    // The same identifier from a pack means something else, so a report of before is outdated.
    assertThat(fingerprint(true)).isNotEqualTo(fingerprint(false));
  }

  private static String fingerprint(boolean ofPack) {
    return new AssessmentFacts.ScopeDecision(
            "a-vault", "other", ofPack, "Label", "in", "Written earlier", "not_required", "human")
        .fingerprint();
  }
}
