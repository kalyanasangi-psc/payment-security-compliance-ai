package com.psc.core.shared.dlp;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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
  void aChangedPinIsGivenAsOneToo() {
    for (String text :
        List.of("PIN changed to 4821", "The PIN of the test card has been reset to 4821")) {
      assertThat(rules.storable(text)).endsWith("to [REDACTED:pin]");
    }
    for (String text : List.of("The PIN policy changed to 2026 rules", "PIN reset in 2026")) {
      assertThat(rules.prohibited(text)).as(text).isFalse();
    }
  }

  @Test
  void aVeryLongPasswordGoesAsAWhole() {
    String text = "db password=" + "Ab1x".repeat(150) + " end\nnext line";
    assertThat(rules.storable(text)).isEqualTo("db password=[REDACTED:password]\nnext line");
    // Where the rule itself saw the end, what follows stays.
    assertThat(rules.storable("ftp://u:" + "Hj5k".repeat(50) + "@host.example/path and more"))
        .isEqualTo("ftp://u:[REDACTED:password]@host.example/path and more");
    for (int size : new int[] {100, 130, 300}) {
      String two = "password=" + "a".repeat(size) + ",password= " + "Zx9w".repeat(3);
      assertThat(rules.storable(two)).doesNotContain("Zx9w", "aa");
      assertThat(rules.storableDetail(two)).doesNotContain("Zx9w", "aa");
    }
  }

  /** The number inside is replaced together with the token around it. */
  @Test
  void aTokenWithACardNumberInsideGoesAsAWhole() {
    String text = "Bearer " + "41111111" + "11111111" + "abcdefXYZqrstuv end";
    assertThat(rules.storable(text)).doesNotContain("4111", "abcdef", "qrstuv").endsWith(" end");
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

  /** The chat's looser rules must not remove just the part by which a value is known. */
  @Test
  void theChatLeavesNoPieceOfAValue() {
    String card = "41111111" + "11111111";
    Map<String, List<String>> texts = new LinkedHashMap<>();
    texts.put("password=Hunter&amp;Rest2xyz", List.of("Hunter", "Rest2"));
    texts.put("Authorization: Bearer Ab3dEf6hIj9kLm2nOp%2Fq5Rs8Tu", List.of("Ab3d", "Rs8T"));
    texts.put("%B" + card + "^DOE/JOHN^28121010000000000?", List.of("4111", "DOE", "2812"));
    texts.put(
        "-----BEGIN PRIVATE " + "KEY-----\nMIGHAgEAMBMGByqGSM49AgEGCCqGSM49\nAwEHBG0wawIBAQQg",
        List.of("MIGH", "AwEH"));
    texts.put("Use PIN%204821 at the terminal", List.of("4821"));
    texts.put("Use PIN&#32;4821 at the terminal", List.of("4821"));
    texts.put("Use PIN+4821 at the terminal", List.of("4821"));
    texts.put("use PIN 4821%35%36", List.of("4821", "%35", "56"));
    texts.put("use PIN 4821&#53;&#54;", List.of("4821", "53", "56"));
    texts.put("use PIN 4821%2535%2536", List.of("4821", "35", "56"));
    texts.put("use PIN %34821", List.of("821"));
    texts.put("key 0123456789ABCDEF0123%34567", List.of("0123", "567"));
    texts.put("ZMK part 0123456789ABCDEF%200123456789ABCDEF", List.of("0123", "CDEF"));
    texts.forEach((text, pieces) ->
        assertThat(rules.chat("Hello. " + text))
            .as(text)
            .contains("[REDACTED:")
            .doesNotContain(pieces.toArray(String[]::new)));

    // Of a PIN in a sentence only the digits go, as ever.
    for (String said : List.of("my PIN is ", "PIN: ", "use PIN ")) {
      assertThat(rules.chat("Hello, " + said + "4821, thanks."))
          .isEqualTo("Hello, " + said + "[REDACTED:pin], thanks.");
    }
    assertThat(rules.chat("PIN 4821, see a%20b &amp; c+d"))
        .isEqualTo("PIN [REDACTED:pin], see a%20b &amp; c+d");
    for (String text :
        List.of("See /docs/key%20rotation?page=2&amp;lang=en", "100% covered", "Q&A + notes")) {
      assertThat(rules.chat(text)).isEqualTo(text);
    }
  }

  /** Every kind beside every other: replacing one must not hide a piece of the next. */
  @Test
  void noTwoSecretsProtectEachOther() {
    String card = "41111111" + "11111111";
    // The text, and the pieces that must not stay.
    Map<String, List<String>> secrets = new LinkedHashMap<>();
    secrets.put(card, List.of("4111", "1111"));
    secrets.put("password=Qw7rTz" + card + "mNb8vC", List.of("Qw7r", "4111", "8vC"));
    secrets.put("password=" + "Hj5k".repeat(80), List.of("Hj5k"));
    secrets.put("Bearer " + "Kd3f" + card + "Lp6sGh2jWe9r", List.of("Kd3f", "4111", "We9r"));
    secrets.put("password=\"" + "Vn4x ".repeat(80) + "\"", List.of("Vn4x"));
    secrets.put("Bearer Ab3dEf6hIj9kLm2nOp%2Fq5Rs8Tu", List.of("Ab3d", "Rs8T"));
    secrets.put("Bearer Bc3dEf6hIj9kLm2nOp&#47;u5Rv8Tu", List.of("Bc3d", "Rv8T"));
    secrets.put(card + "=29121010000098765432", List.of("4111", "2912", "9876"));
    secrets.put("AKIA" + "Z7Y6X5W4V3U2T1S0", List.of("Z7Y6", "T1S0"));
    secrets.put("PIN: 4821", List.of("4821"));
    List<String> left = new ArrayList<>();
    for (var one : secrets.entrySet()) {
      for (var two : secrets.entrySet()) {
        for (String between : List.of(" ", ",", ";", "\n", " | ", "&x=")) {
          String text = "a " + one.getKey() + between + two.getKey() + " b";
          String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8);
          for (String form :
              List.of(text, encoded, URLEncoder.encode(encoded, StandardCharsets.UTF_8))) {
            for (String kept :
                List.of(rules.storable(form), rules.storableDetail(form), rules.chat(form))) {
              Stream.concat(one.getValue().stream(), two.getValue().stream())
                  .filter(kept::contains)
                  .forEach(piece -> left.add(piece + " of <" + form + "> in <" + kept + ">"));
            }
          }
        }
      }
    }
    assertThat(left).isEmpty();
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
      rules.chat(part.repeat(8000 / part.length()));
    }
    assertThat(System.nanoTime() - started).isLessThan(8_000_000_000L);
  }

  /** A hit every few characters, and behind each of them no end before that of the whole text. */
  @Test
  void theLongestDraftIsCheckedQuickly() {
    long started = System.nanoTime();
    for (String part : List.of("pass=%41", "password=" + "a".repeat(120) + "%41", "pass=%2541")) {
      assertThat(rules.storable(part.repeat(50_000 / part.length()))).doesNotContain("%41");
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
