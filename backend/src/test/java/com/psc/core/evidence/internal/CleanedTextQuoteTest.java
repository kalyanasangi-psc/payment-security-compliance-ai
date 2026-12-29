package com.psc.core.evidence.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CleanedTextQuoteTest {

  private static final List<String> PAGES =
      List.of("Key review\nMFA: on\nAll keys were reviewed\n", "by the team. The key is 42.\n");

  @ParameterizedTest
  @ValueSource(
      strings = {"MFA: on", "All keys were reviewed", "keys were\n reviewed by the", "key is 42."})
  void wholeWordsOrAWholeLineAreFound(String quote) {
    assertThat(CleanedText.locate(PAGES, quote)).isPositive();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", " ", "e", "were", "MFA", "ll keys were", "All keys were review", "key is 4"})
  void lettersPartsOfWordsAndSingleWordsAreNot(String quote) {
    assertThat(CleanedText.locate(PAGES, quote)).isZero();
  }

  @Test
  void aQuoteFoundFirstInsideAWordIsStillFoundLater() {
    assertThat(CleanedText.locate(List.of("prekeys were kept; keys were kept"), "keys were kept"))
        .isEqualTo(1);
  }
}
