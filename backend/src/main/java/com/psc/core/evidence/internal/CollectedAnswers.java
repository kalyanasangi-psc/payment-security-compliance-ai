package com.psc.core.evidence.internal;

import com.psc.core.packregistry.PackCatalogue.CollectedAnswer;
import com.psc.core.packregistry.PackCatalogue.EveryPassed;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.packregistry.PackCatalogue.Question;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.BooleanNode;

/**
 * What a collected file says about the questions of a pack (ADR-0025 amendment 5): suggestions for
 * the person who answers them, never answers. If a part could not be read, or if nothing fits,
 * there is no suggestion: missing is not the same as "no".
 */
final class CollectedAnswers {

  private static final String FORMAT = "psc-collected-1";

  /** A part that could not be read, and why (a code). */
  record NotRead(String part, String reason) {}

  /**
   * The parts of a collected file that matter here.
   *
   * @param limits what the system leaves out without saying so, in words; or null
   */
  record Collected(JsonNode data, List<NotRead> notRead, String limits) {

    Collected {
      notRead = List.copyOf(notRead);
    }
  }

  private CollectedAnswers() {}

  /** The collected file in a cleaned document; empty if it is something else. */
  static Optional<Collected> read(JsonMapper json, byte[] document) {
    JsonNode units;
    try {
      units = json.readTree(new String(document, StandardCharsets.UTF_8)).path("units");
    } catch (JacksonException e) {
      return Optional.empty();
    }
    JsonNode content = units.path(0).path("content");
    if (units.size() != 1
        || !FORMAT.equals(content.path("format").asString(""))
        || !content.path("notRead").isArray()) {
      return Optional.empty();
    }
    List<NotRead> notRead = new ArrayList<>();
    content
        .path("notRead")
        .forEach(n ->
            notRead.add(
                new NotRead(n.path("part").asString(""), n.path("reason").asString("unknown"))));
    return Optional.of(
        new Collected(
            content.path("data"), notRead, content.path("data").path("limits").asString(null)));
  }

  /** Values by fact, for those questions of the definition that the file answers. */
  static Map<String, JsonNode> of(
      Collected file, EvidenceDefinition definition, String provider, String capability) {
    Map<String, JsonNode> answers = new TreeMap<>();
    if (!file.notRead().isEmpty() || !definition.accepts(provider)) {
      return answers;
    }
    definition.mappings().stream()
        .filter(m -> m.provider().equals(provider) && m.capability().equals(capability))
        .flatMap(m -> m.answers().stream())
        .forEach(a -> {
          Optional<Question> question =
              definition.questions().stream().filter(q -> q.fact().equals(a.fact())).findFirst();
          JsonNode value = value(file.data(), a);
          if (question.isPresent() && EvidenceReadingService.fits(question.get(), value)) {
            answers.put(a.fact(), value);
          }
        });
    return answers;
  }

  private static JsonNode value(JsonNode data, CollectedAnswer answer) {
    if (answer.every() != null) {
      return every(data, answer.every());
    }
    JsonNode at = data;
    for (String step : answer.field().split("\\.")) {
      at = at.path(step);
    }
    return at;
  }

  /**
   * True or false; null if the state of an entry is not known, or if a list has no entry that fits:
   * one job with a passed check says nothing about the jobs beside it that have none.
   */
  private static JsonNode every(JsonNode data, EveryPassed rule) {
    List<JsonNode> lists = List.of(data);
    String[] steps = rule.items().split("\\.");
    for (int i = 0; i < steps.length; i++) {
      List<JsonNode> next = new ArrayList<>();
      for (JsonNode list : lists) {
        JsonNode at = list.path(steps[i]);
        if (i == steps.length - 1) {
          next.add(at);
        } else {
          at.forEach(next::add);
        }
      }
      lists = next;
    }
    boolean passed = true;
    for (JsonNode list : lists) {
      Boolean all = passed(list, rule);
      if (all == null) {
        return null;
      }
      passed &= all;
    }
    return lists.isEmpty() ? null : BooleanNode.valueOf(passed);
  }

  private static Boolean passed(JsonNode list, EveryPassed rule) {
    boolean found = false;
    boolean passed = true;
    for (JsonNode entry : list) {
      String name = entry.path(rule.name()).asString("").toLowerCase(Locale.ROOT);
      if (rule.contains().stream().noneMatch(w -> name.contains(w.toLowerCase(Locale.ROOT)))) {
        continue;
      }
      String state = entry.path(rule.state()).asString("");
      if (state.isBlank()) {
        return null;
      }
      found = true;
      passed &= rule.passed().contains(state);
    }
    return found ? passed : null;
  }
}
