package com.psc.core.discovery.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.discovery.internal.persistence.DiscoveryStore.FactRow;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** The last word is a person's; the AI only brings values up for confirmation. */
class FactStatesTest {

  private static final JsonNode YES = JsonNodeFactory.instance.booleanNode(true);
  private static final JsonNode NO = JsonNodeFactory.instance.booleanNode(false);
  private static final UUID PERSON = UUID.randomUUID();
  private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-29T10:00:00Z");
  private static final UUID MESSAGE = UUID.randomUUID();

  private static FactRow person(int at, JsonNode value) {
    return row(at, value, PERSON, null, null, null);
  }

  private static FactRow read(int at, JsonNode value) {
    return row(at, value, null, UUID.randomUUID(), null, START.plusMinutes(at));
  }

  private static FactRow row(
      int at,
      JsonNode value,
      UUID by,
      UUID message,
      UUID evidenceVersion,
      OffsetDateTime sourceAt) {
    return new FactRow(
        at,
        UUID.randomUUID(),
        "environment.x",
        null,
        value,
        null,
        by,
        message,
        null,
        evidenceVersion,
        null,
        null,
        sourceAt,
        START.plusMinutes(at));
  }

  private static String state(FactRow... rows) {
    return FactStates.of(List.of(rows)).state();
  }

  @Test
  void onlyAPersonConfirms() {
    assertThat(state()).isEqualTo("missing");
    assertThat(state(read(1, YES))).isEqualTo("to_confirm");
    assertThat(state(read(1, YES), read(2, YES))).isEqualTo("to_confirm");
    assertThat(FactStates.of(List.of(read(1, YES))).value()).isNull();
    assertThat(state(read(1, YES), person(2, YES))).isEqualTo("confirmed");
    assertThat(FactStates.of(List.of(read(1, YES), person(2, NO))).value()).isEqualTo(NO);
    assertThat(state(read(1, null))).isEqualTo("unknown");
    assertThat(state(person(1, YES), person(2, null))).isEqualTo("unknown");
    assertThat(state(person(1, null), read(2, YES))).isEqualTo("to_confirm");
  }

  @Test
  void whatDiffersIsAContradictionUntilAPersonDecides() {
    FactStates.Known two = FactStates.of(List.of(read(1, YES), read(2, NO)));
    assertThat(two.state()).isEqualTo("contradiction");
    assertThat(two.value()).isNull();
    assertThat(two.candidates()).hasSize(2);
    FactStates.Known against = FactStates.of(List.of(person(1, YES), read(2, NO)));
    assertThat(against.state()).isEqualTo("contradiction");
    assertThat(against.value()).isNull();
    assertThat(against.candidates()).hasSize(2);
    assertThat(state(person(1, YES), read(2, NO), person(3, YES))).isEqualTo("confirmed");
    assertThat(state(person(1, YES), read(2, YES))).isEqualTo("confirmed");
  }

  @Test
  void whatWasSettledIsNotBroughtUpAgain() {
    UUID evidence = UUID.randomUUID();
    FactRow fromMessage = row(1, YES, null, MESSAGE, null, START);
    FactRow fromEvidence = row(2, YES, null, null, evidence, null);
    List<FactRow> settled = List.of(fromEvidence, person(5, NO));
    // The same source and value.
    assertThat(FactStates.isNews(List.of(fromMessage), fromMessage)).isFalse();
    assertThat(FactStates.isNews(settled, fromEvidence)).isFalse();
    // Written before the person decided, or after.
    assertThat(FactStates.isNews(settled, row(9, YES, null, MESSAGE, null, START.plusMinutes(4))))
        .isFalse();
    assertThat(FactStates.isNews(settled, row(9, YES, null, MESSAGE, null, START.plusMinutes(6))))
        .isTrue();
    // Other evidence, and nothing new.
    assertThat(FactStates.isNews(settled, row(9, YES, null, null, UUID.randomUUID(), null)))
        .isTrue();
    assertThat(FactStates.isNews(settled, row(9, NO, null, null, UUID.randomUUID(), null)))
        .isFalse();
    assertThat(FactStates.isNews(List.of(), row(9, null, null, MESSAGE, null, START))).isTrue();
  }
}
