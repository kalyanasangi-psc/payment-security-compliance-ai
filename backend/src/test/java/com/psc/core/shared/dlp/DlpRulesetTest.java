package com.psc.core.shared.dlp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The packaged DLP rule set as Core uses it: log scrubbing and the version (ADR-0010 amd. 1). */
class DlpRulesetTest {

  private static final String PAN = "4111111111111111";
  // Secret-shaped values are assembled at runtime so no literal in the source resembles one.
  private static final String TOKEN = "abcdefghij" + "klmnopqrstuvwx";
  private static final String KEY_ID = "AK" + "IA" + "ABCDEFGHIJKLMNOP";
  private static final String PIN_BLOCK = "0412AC89" + "EF67BD01";
  private final DlpRuleset rules = DlpRuleset.packaged();

  @Test
  void thePackagedRuleSetIsVersioned() {
    assertThat(rules.version()).matches("[0-9]+\\.[0-9]+\\.[0-9]+");
  }

  @Test
  void prohibitedValuesAreScrubbedFromLogLines() {
    String line =
        "card="
            + PAN
            + " spaced=4111 1111 1111 1111 track=;"
            + PAN
            + "=2812101000000000? cvv: 123"
            + " password=Sup3rSecret! Authorization: Bearer "
            + TOKEN
            + " key "
            + KEY_ID
            + " -----BEGIN RSA PRIVATE KEY----- pin block: "
            + PIN_BLOCK;
    String scrubbed = rules.scrub(line);
    assertThat(scrubbed)
        .doesNotContain(PAN)
        .doesNotContain("4111 1111 1111 1111")
        .doesNotContain("Sup3rSecret")
        .doesNotContain(TOKEN)
        .doesNotContain(KEY_ID)
        .doesNotContain("BEGIN RSA PRIVATE KEY")
        .doesNotContain(PIN_BLOCK)
        .doesNotContain("cvv: 123")
        .contains("[REDACTED:pan]", "[REDACTED:password]", "[REDACTED:token]");
  }

  @Test
  void reviewEvasionsAreScrubbed() {
    String password = "pw" + "Value123";
    String github = "gh" + "p_" + "a".repeat(36);
    String fullwidth = "４１１１ １１１１ １１１１ １１１１";
    String[] lines = {
      "Order 2024 4111 1111 1111 1111 shipped",
      "card " + fullwidth,
      "card 4111\u200e1111\u200e1111\u200e1111",
      "DB_PASSWORD=" + password,
      "password: \"my " + password + ", word\"",
      "jdbc:postgresql://app:" + password + "@db:5432/psc",
      "export TOKEN_VALUE=" + github,
      "card_cvv: 123",
      "cards 4111111111111111 5555555555554444",
      "p\u0301assword=" + password,
      "spring.security.oauth2.client.registration.cognito.client-secret=" + password,
      "account_pin: 4821",
      "android_keystore_aes_key: " + "0123456789abcdef".repeat(2),
    };
    for (String line : lines) {
      String scrubbed = rules.scrub(line);
      assertThat(scrubbed).as(line).contains("[REDACTED:");
      assertThat(scrubbed)
          .doesNotContain("4111 1111")
          .doesNotContain("4111111111111111")
          .doesNotContain("5555555555554444")
          .doesNotContain("5555554444")
          .doesNotContain(password)
          .doesNotContain(github)
          .doesNotContain("１１１１")
          .doesNotContain(": 123")
          .doesNotContain("4821")
          .doesNotContain("0123456789abcdef0123456789abcdef");
    }
  }

  @Test
  void textThatIsStoredIsCheckedWithEveryRule() {
    String random = "q9Xv2LmZ7tRk" + "4WsB8nYc1HdP";
    String[] lines = {
      "My PIN is 4821 and that is all",
      "The CVV was 123",
      "{\"kty\":\"EC\",\"d\":\"" + random + "\"}",
      "signing_salt: " + random,
      "tag 5A08" + "4111111111111111" + "5F2403281231",
    };
    for (String line : lines) {
      assertThat(rules.clean(line)).as(line).contains("[REDACTED:").doesNotContain(random);
    }
    assertThat(rules.clean(lines[4])).doesNotContain("41111111");
    String word = "Summer" + "2024!";
    for (String text :
        List.of(
            "the password is " + word,
            "Our secret was still: " + word,
            "PIN 4821",
            "PIN is: 4821",
            "my PIN is now 4821",
            "the PIN of the test card is 4821")) {
      assertThat(rules.clean(text))
          .as(text)
          .contains("[REDACTED:")
          .doesNotContain("4821")
          .doesNotContain(word);
    }
    for (String text :
        List.of(
            "PIN blocks follow ISO 9564.",
            "The password is changed every 90 days.",
            "The PIN is changed every 90 days; keys live in the HSM.",
            "The PIN pad id is 0b7c4e7a-2a41-4a8e-9a43-0c1b2d3e4f50.",
            "On 2026-12-07 we moved 3 databases to the new network 10.20.0.0/16.")) {
      assertThat(rules.clean(text)).isEqualTo(text);
    }
    long started = System.nanoTime();
    rules.clean("ab ".repeat(2600));
    rules.clean("a".repeat(8000));
    rules.clean(("ab" + " ".repeat(60)).repeat(125));
    rules.clean("pin is ".repeat(1100));
    rules.clean("password is ".repeat(660));
    assertThat(System.nanoTime() - started).isLessThan(5_000_000_000L);
  }

  @Test
  void ordinaryNumbersAndIdentifiersAreKept() {
    String line =
        "2026-12-07T10:00:00.123Z took 1765100000123 ms order 4111111111111112"
            + " id 0b7c4e7a-2a41-4a8e-9a43-0c1b2d3e4f50 port 8080 pin_retry_timeout_ms: 30000";
    assertThat(rules.scrub(line)).isEqualTo(line);
  }

  @Test
  void panDetectionMatchesThePythonValidator() {
    assertThat(DlpRuleset.isPan(PAN)).isTrue();
    assertThat(DlpRuleset.isPan("378282246310005")).isTrue();
    assertThat(DlpRuleset.isPan("4111111111111112")).isFalse();
    assertThat(DlpRuleset.isPan("1111111111111117")).isFalse();
    String text = "12 4111 1111 1111 1111 34";
    assertThat(DlpRuleset.containsPan(text, 0, text.length())).isTrue();
  }

  @Test
  void anInvalidRuleSetIsRefused() {
    JsonMapper json = JsonMapper.builder().build();
    assertThatThrownBy(
            () -> DlpRuleset.parse(json.readTree("{\"schema\":\"other\",\"version\":\"1.0.0\"}")))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            DlpRuleset.parse(
                json.readTree(
                    "{\"schema\":\"psc-dlp-ruleset/1\",\"version\":\"1.0.0\",\"rules\":[]}")))
        .hasMessageContaining("no log-scrubbing rules");
  }
}
