package com.psc.core.transition.internal.guard;

import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.text.VisibleText;
import java.util.Optional;

/**
 * G13: free text makes no certification or official-compliance claims and holds no data that the
 * DLP rules prohibit; such text is refused before it is stored.
 */
public final class G13RestrictedVocabulary implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    return check(c.proposal().rationale(), c.vocabulary())
        .map(v -> GuardResult.reject(v.code(), v.message()));
  }

  /** Applies G13 to any free text (scope justifications, review rationales, comments). */
  public static Optional<Violation> check(String text, Vocabulary vocabulary) {
    // As written and as people see it: invisible characters must not hide a word or a number.
    String visible = text == null ? null : VisibleText.of(text);
    if (text != null && (prohibited(text) || prohibited(visible))) {
      return Optional.of(
          new Violation("TEXT_PROHIBITED_DATA", "The text contains data that must not be stored"));
    }
    if (vocabulary.restricted(text)
        || vocabulary.restricted(visible)
        || (text != null && vocabulary.restricted(VisibleText.folded(text)))) {
      return Optional.of(
          new Violation(
              "GUARDRAIL_G13_RESTRICTED_VOCABULARY",
              "Certification or official compliance claims are not allowed"));
    }
    return Optional.empty();
  }

  private static boolean prohibited(String text) {
    return !DlpRuleset.packaged().scrub(text).equals(text);
  }
}
