package com.psc.core.transition.internal.guard;

import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.text.VisibleText;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * G13: free text makes no certification or official-compliance claims and holds no data that the
 * DLP rules prohibit; such text is refused before it is stored.
 */
public final class G13RestrictedVocabulary implements Guard {

  /** An IPv4 address, also with a port or the size of a network. */
  private static final Pattern ADDRESS =
      Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}(?:[:/][0-9]{1,5})?");

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    return check(c.proposal().rationale(), c.vocabulary())
        .map(v -> GuardResult.reject(v.code(), v.message()));
  }

  /** Applies G13 to any free text (scope justifications, review rationales, comments). */
  public static Optional<Violation> check(String text, Vocabulary vocabulary) {
    if (text != null && prohibited(text)) {
      return Optional.of(
          new Violation("TEXT_PROHIBITED_DATA", "The text contains data that must not be stored"));
    }
    return wording(text, vocabulary);
  }

  /** The same for a list whose entries were checked one by one (see {@code Guardrails}). */
  public static Optional<Violation> entries(List<String> entries, Vocabulary vocabulary) {
    String numbers =
        entries.stream()
            .filter(e -> !ADDRESS.matcher(e).matches())
            .collect(Collectors.joining("\n"));
    return DlpRuleset.packaged().prohibitedDetail(numbers)
        ? check(numbers, vocabulary)
        : wording(String.join("\n", entries), vocabulary);
  }

  private static Optional<Violation> wording(String text, Vocabulary vocabulary) {
    // As written and as people see it: invisible characters must not hide a word.
    String visible = text == null ? null : VisibleText.of(text);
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
    return DlpRuleset.packaged().prohibited(text);
  }
}
