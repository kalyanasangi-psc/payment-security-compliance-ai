package com.psc.core.reporting.internal;

import com.psc.core.reporting.ReportDrafts;
import com.psc.core.reporting.internal.persistence.ReportTextStore;
import com.psc.core.shared.text.VisibleText;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link ReportDrafts}: the numbers come from the same data as the report's tables. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ReportDraftsService implements ReportDrafts {

  private static final int MAX_TEXT = 4000;
  private static final Pattern PLACE = Pattern.compile("\\{([^{}]*)\\}");
  // A count stands alone: joined to something it would make another number or an id.
  private static final Pattern ALONE =
      Pattern.compile("(?<!\\S)\\{[^{}]*\\}(?=$|\\s|[.,;:!?)]+(?:$|\\s))");
  // Whatever reads as a number, and every letter that is not Latin: other scripts have numerals
  // too.
  private static final Pattern NUMBER =
      Pattern.compile("[\\p{N}%\\u2030]|[\\p{L}&&[^\\p{IsLatin}]]|\\R");
  // Never complete; the meaning of every number is therefore written next to it.
  private static final Pattern WORDS =
      Pattern.compile(
          "\\b(?:zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|\\w+teen"
              + "|(?:twen|thir|for|fif|six|seven|eigh|nine)ty|hundreds?|thousands?|millions?|dozens?"
              + "|couple|several|most|few|half|halves|thirds?|quarters?|twice|percent\\w*|per\\s+cent|both|majority"
              + "|all|every|everything|none|no|nothing|fully|completely|entirely"
              + "|compl(?:y|ies|ied|iant|iance)|conform\\w*|certif\\w*|satisf\\w*|fulfil\\w*"
              + "|pass(?:es|ed)?|meets?|met|ready|complete|secure|without|effective\\w*|adequate\\w*|sufficien\\w*|approved|accepted"
              + "|resolved|achiev\\w*|success\\w*|in\\s+place|in\\s+order|flawless|perfect\\w*|each|any|only|single)\\b",
          Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

  private static final Pattern ROMAN = Pattern.compile("\\b[IVXLCDM]{2,}\\b");
  // Brackets hold the meaning Core writes; a row of blanks would look like a new line.
  private static final Pattern LAYOUT = Pattern.compile("[()\\[\\]]|[\\s\\p{Z}]{2,}");

  private final ReportBuilder builder;
  private final ReportService reports;
  private final ReportTextStore texts;
  private final Guardrails guardrails;

  ReportDraftsService(
      ReportBuilder builder, ReportService reports, ReportTextStore texts, Guardrails guardrails) {
    this.builder = builder;
    this.reports = reports;
    this.texts = texts;
    this.guardrails = guardrails;
  }

  @Override
  public Basis basis(VersionContext version) {
    return builder.basis(version);
  }

  @Override
  public UUID keepText(
      VersionContext version, UUID runId, String results, String part, String text) {
    Basis basis = builder.basis(version);
    if (!basis.results().equals(results)) {
      throw changed();
    }
    String filled = filled(text, basis);
    // With the texts it will stand next to, and with its numbers.
    List<String> all = new ArrayList<>(texts.about(version.versionId(), results));
    all.add(filled);
    for (String seen : List.of(filled, String.join(" ", all))) {
      List<Map<String, String>> violations = guardrails.freeText(seen);
      if (!violations.isEmpty()) {
        throw ApiException.rejected("The text was refused", violations);
      }
    }
    UUID id = UUID.randomUUID();
    texts.insert(id, version.versionId(), runId, part, filled, results);
    return id;
  }

  static ApiException changed() {
    return ApiException.conflict("CONFLICT", "The results have changed; read them again");
  }

  /** Puts each number in with its meaning; refuses what only the data may say. */
  static String filled(String text, Basis basis) {
    Map<String, Count> counts =
        basis.counts().stream().collect(Collectors.toMap(Count::name, Function.identity()));
    if (LAYOUT.matcher(text).find()) {
      throw refused("TEXT_LAYOUT", "No round or square brackets and no blanks in a row");
    }
    String rest = ALONE.matcher(text).replaceAll(" ");
    if (rest.indexOf('{') >= 0 || rest.indexOf('}') >= 0) {
      throw refused(
          "TEXT_COUNT_UNKNOWN",
          "Curly brackets are only for the name of a count, between spaces or before a full stop");
    }
    // The longest first, so that no id is taken for a part of another one.
    List<String> ids =
        basis.gaps().stream()
            .map(Gap::requirementId)
            .sorted((a, b) -> Integer.compare(b.length(), a.length()))
            .toList();
    for (String id : ids) {
      // An id without a letter reads as a number unless the text says what it is.
      String before =
          id.chars().anyMatch(Character::isLetter)
              ? "(?<![\\p{Alnum}._:-])"
              : "(?i:\\brequirement\\s)";
      rest = rest.replaceAll(before + Pattern.quote(id) + "(?![\\p{Alnum}_:-]|\\.\\p{Alnum})", " ");
    }
    // Also as it looks: letters of another width or with accents read the same.
    String looks = VisibleText.folded(rest);
    if (NUMBER.matcher(rest).find() || NUMBER.matcher(looks).find()) {
      throw refused(
          "TEXT_NUMBER_NOT_FROM_DATA",
          "One line; a number is written as the name of a count in curly brackets, and only"
              + " requirements with a gap are named");
    }
    if (WORDS.matcher(rest).find() || WORDS.matcher(looks).find() || ROMAN.matcher(rest).find()) {
      throw refused(
          "TEXT_JUDGES", "No number in words, no \"all\" or \"none\", and no result of its own");
    }
    Matcher places = PLACE.matcher(text);
    StringBuilder out = new StringBuilder();
    while (places.find()) {
      Count count = counts.get(places.group(1));
      if (count == null) {
        throw refused("TEXT_COUNT_UNKNOWN", "Only the counts that were given can be named");
      }
      places.appendReplacement(
          out, Matcher.quoteReplacement(count.value() + " (" + count.label() + ")"));
    }
    places.appendTail(out);
    if (out.length() > MAX_TEXT) {
      throw refused("TEXT_TOO_LONG", "The text is too long");
    }
    return out.toString();
  }

  private static ApiException refused(String code, String message) {
    return ApiException.rejected(
        "The text was refused", List.of(Map.of("code", code, "message", message)));
  }

  @Override
  public boolean described(VersionContext version) {
    return !texts.about(version.versionId(), builder.fingerprint(version)).isEmpty();
  }

  @Override
  public void make(UUID assessmentId, UUID versionId) {
    reports.makeDraft(assessmentId, versionId);
  }
}
