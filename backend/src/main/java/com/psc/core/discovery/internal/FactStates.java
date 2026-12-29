package com.psc.core.discovery.internal;

import com.psc.core.discovery.internal.persistence.DiscoveryStore.FactRow;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * What is known of one fact, from everything recorded about it. The last word of a person counts.
 * The AI never settles anything: one value it read waits for confirmation, and a value that differs
 * from a person's, or from another it read, is a contradiction that a person resolves.
 */
final class FactStates {

  static final String MISSING = "missing";
  static final String TO_CONFIRM = "to_confirm";
  static final String CONFIRMED = "confirmed";
  static final String UNKNOWN = "unknown";
  static final String CONTRADICTION = "contradiction";

  /** {@code value} only when confirmed; {@code candidates} are the values on the table. */
  record Known(String state, JsonNode value, List<FactRow> candidates) {

    Known {
      candidates = List.copyOf(candidates);
    }
  }

  private FactStates() {}

  /** {@code rows} are those of one fact (and component), oldest first. */
  static Known of(List<FactRow> rows) {
    Optional<FactRow> person = lastOfPerson(rows);
    Map<JsonNode, FactRow> read = new LinkedHashMap<>();
    rows.stream()
        .filter(r -> r.recordedBy() == null && r.value() != null)
        .filter(r -> person.isEmpty() || r.seq() > person.get().seq())
        .forEach(r -> read.put(r.value(), r));
    JsonNode said = person.map(FactRow::value).orElse(null);
    if (said != null) {
      read.remove(said);
      List<FactRow> candidates = new ArrayList<>(List.of(person.get()));
      candidates.addAll(read.values());
      return read.isEmpty()
          ? new Known(CONFIRMED, said, candidates)
          : new Known(CONTRADICTION, null, candidates);
    }
    if (read.isEmpty()) {
      return new Known(rows.isEmpty() ? MISSING : UNKNOWN, null, List.of());
    }
    return new Known(
        read.size() == 1 ? TO_CONFIRM : CONTRADICTION, null, new ArrayList<>(read.values()));
  }

  static Optional<FactRow> lastOfPerson(List<FactRow> rows) {
    return rows.stream().filter(r -> r.recordedBy() != null).reduce((a, b) -> b);
  }

  /** False when {@code inference} says what is already recorded, or was settled by a person. */
  static boolean isNews(List<FactRow> rows, FactRow inference) {
    for (FactRow r : rows) {
      if (r.recordedBy() == null
          && java.util.Objects.equals(r.value(), inference.value())
          && java.util.Objects.equals(r.messageId(), inference.messageId())
          && java.util.Objects.equals(r.evidenceVersionId(), inference.evidenceVersionId())) {
        return false;
      }
    }
    Optional<FactRow> person = lastOfPerson(rows);
    if (person.isEmpty()) {
      return true;
    }
    if (inference.value() == null || inference.value().equals(person.get().value())) {
      return false;
    }
    // What was written in the chat before a person decided was known to them.
    return inference.messageId() == null || inference.sourceAt().isAfter(person.get().createdAt());
  }
}
