package com.psc.core.shared.dlp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The examples shared with the evidence service: both must come to the same answer (FR-ING-04). */
class DlpExamplesTest {

  private static final Path FILE = Path.of("../libs/psc-dlp/tests/dlp/examples.json");
  private final DlpRuleset rules = DlpRuleset.packaged();

  @Test
  void prohibitedTextsAreFoundAndCutOut() throws Exception {
    List<String> texts = examples("prohibited");
    texts.addAll(examples("onlyCore"));
    assertThat(texts).hasSizeGreaterThan(25);
    for (String text : texts) {
      assertThat(rules.prohibited(text)).as(text).isTrue();
      String kept = rules.storable(text);
      assertThat(kept).as(text).contains("[REDACTED:");
      assertThat(rules.prohibited(kept)).as(kept).isFalse();
      assertThat(kept)
          .doesNotContain(
              "1111 1111", "11111111", "Summer", "4821", "q9Xv", "Tls1234", "Base-2024");
    }
  }

  @Test
  void harmlessTextsStayAsTheyAre() throws Exception {
    List<String> texts = examples("harmless");
    assertThat(texts).hasSizeGreaterThan(15);
    for (String text : texts) {
      assertThat(rules.prohibited(text)).as(text).isFalse();
      assertThat(rules.storable(text)).isEqualTo(text);
    }
  }

  @Test
  void charactersNobodySeesHideNothing() {
    assertThat(rules.prohibited("4111\u200b1111\u00001111\u00011111")).isTrue();
    assertThat(rules.prohibited("PIN\u2063 is 48\u200d21")).isTrue();
  }

  /** A later layer reads the plus of a password as a blank and would leave its end. */
  @Test
  void anEncodedPasswordLeavesNothingBehind() {
    for (String text :
        List.of("a DB_PASSWORD%3DAb1x%2BQ9zrest b", "a DB_PASSWORD%253DAb1x%252BQ9zrest b")) {
      assertThat(rules.storable(text)).isEqualTo("[REDACTED:password]");
    }
  }

  @Test
  void aVeryLongPasswordGoesAsAWhole() {
    String text = "db password=" + "Ab1x".repeat(150) + " end";
    assertThat(rules.storable(text)).isEqualTo("db password=[REDACTED:password] end");
  }

  /** Such a value is more than what its rule matches, so nothing beside it stays either. */
  @Test
  void aTrackOrAPrivateKeyLeavesNothingBehind() {
    String track = "41111111" + "11111111";
    for (String text :
        List.of(
            "scan %B" + track + "^HOLDER/ANNA^2912101000000000000? .txt",
            "scan ;" + track + "=29121010000012345678? .txt",
            "scan " + track + "%3D29121010000012345678 .txt")) {
      assertThat(rules.storable(text)).isEqualTo("[REDACTED:track_data]");
      assertThat(rules.storableDetail(text)).isEqualTo("[REDACTED:track_data]");
    }
    String key =
        "-----BEGIN OPENSSH PRIVATE " + "KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\nAAAABG5vbmU\n";
    assertThat(rules.storable("Notes\n" + key)).isEqualTo("[REDACTED:private_key]");
    assertThat(rules.storableDetail(key)).isEqualTo("[REDACTED:private_key]");
  }

  /** The audit's net reads encoded text, too, and leaves only whole identifiers alone. */
  @Test
  void aDetailKeepsIdentifiersOnly() {
    String id = "41111111-1111-4111-8111-111111111111";
    assertThat(rules.storableDetail(id + ":SDS-1.1")).isEqualTo(id + ":SDS-1.1");
    assertThat(rules.storableDetail("pack 4111%201111%201111%201111")).contains("[REDACTED:pan]");
    assertThat(rules.storableDetail(id + " 4111 1111 1111 1111")).isEqualTo(id + " [REDACTED:pan]");
    // Chip data does not hide beside a fingerprint.
    assertThat(rules.prohibitedDetail("5A08" + "41111111" + "11111111 " + "ab".repeat(32)))
        .isTrue();
    assertThat(rules.prohibitedDetail("ab".repeat(32) + " 5A08" + "41111111" + "11111111"))
        .isTrue();
    assertThat(rules.prohibitedDetail("ab".repeat(32))).isFalse();
    assertThat(rules.prohibitedDetail("[REDACTED:4111111111111111]")).isTrue();
  }

  @Test
  void longTextsAreCheckedQuickly() {
    long started = System.nanoTime();
    for (String part :
        List.of("ab ", "a", "pin is ", "password is ", "5A ", "5A08", "1", "%25", "&#37;", "4 ")) {
      rules.storable(part.repeat(8000 / part.length()));
    }
    assertThat(System.nanoTime() - started).isLessThan(8_000_000_000L);
  }

  private static List<String> examples(String list) throws Exception {
    JsonNode file = JsonMapper.builder().build().readTree(Files.readString(FILE));
    List<String> texts = new ArrayList<>();
    for (JsonNode example : file.path(list)) {
      String text = example.asString();
      for (var value : file.path("values").properties()) {
        StringBuilder whole = new StringBuilder();
        value.getValue().forEach(part -> whole.append(part.asString()));
        text = text.replace("{" + value.getKey() + "}", whole);
      }
      texts.add(text);
    }
    return texts;
  }
}
