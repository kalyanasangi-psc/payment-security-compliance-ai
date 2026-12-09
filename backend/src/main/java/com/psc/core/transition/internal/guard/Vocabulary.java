package com.psc.core.transition.internal.guard;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Versioned term lists for G8, G9 and G13 ({@code guardrails/vocabulary-v1.json}). Matching is
 * case-insensitive on whole words or phrases. These are heuristics that need expert review.
 */
public final class Vocabulary {

  private final String version;
  private final List<Pattern> restricted;
  private final List<String> scopeReduction;
  private final List<String> independentBasis;
  private final List<Pattern> missingEvidence;

  private Vocabulary(JsonNode doc) {
    this.version = doc.path("version").asString();
    this.restricted = new ArrayList<>();
    for (JsonNode pattern : doc.path("restrictedPatterns")) {
      restricted.add(
          Pattern.compile(pattern.asString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
    }
    this.scopeReduction = strings(doc.path("scopeReductionTerms"));
    this.independentBasis = strings(doc.path("independentScopeBasisTerms"));
    this.missingEvidence = new ArrayList<>();
    for (JsonNode p : doc.path("missingEvidencePatterns")) {
      missingEvidence.add(
          Pattern.compile(p.asString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
    }
  }

  /** Loads the bundled vocabulary. */
  public static Vocabulary load(JsonMapper json) {
    try (InputStream in = Vocabulary.class.getResourceAsStream("/guardrails/vocabulary-v1.json")) {
      if (in == null) {
        throw new IllegalStateException("guardrail vocabulary missing");
      }
      return new Vocabulary(json.readTree(in));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public String version() {
    return version;
  }

  /** G13: true when the text uses restricted certification or compliance claims. */
  public boolean restricted(String text) {
    return text != null && restricted.stream().anyMatch(p -> p.matcher(text).find());
  }

  /** G9: mentions a scope-reduction technique (encryption, tokenization, segmentation). */
  public boolean mentionsScopeReduction(String text) {
    return containsAny(text, scopeReduction);
  }

  /** G9: states a basis for exclusion independent of scope-reduction techniques. */
  public boolean hasIndependentScopeBasis(String text) {
    return containsAny(text, independentBasis);
  }

  /** G8: the text infers its conclusion from missing evidence. */
  public boolean infersFromMissingEvidence(String text) {
    return text != null && missingEvidence.stream().anyMatch(p -> p.matcher(text).find());
  }

  private static boolean containsAny(String text, List<String> terms) {
    if (text == null) {
      return false;
    }
    String lower = text.toLowerCase(Locale.ROOT);
    return terms.stream().anyMatch(lower::contains);
  }

  private static List<String> strings(JsonNode array) {
    List<String> result = new ArrayList<>();
    for (JsonNode n : array) {
      result.add(n.asString().toLowerCase(Locale.ROOT));
    }
    return List.copyOf(result);
  }
}
