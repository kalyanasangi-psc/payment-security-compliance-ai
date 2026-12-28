package com.psc.core.evidence.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.EvidenceContent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

/** Core reads cleaned files only: nothing outside the folder, also not through links. */
class LocalEvidenceContentTest {

  private static final String TENANT = "10000000-0000-4000-8000-000000000001";
  private static final String UPLOAD = "20000000-0000-4000-8000-000000000001";
  private static final String KEY = TENANT + "/" + UPLOAD + "/cleaned.json";

  @TempDir Path state;

  private Path cleaned;
  private EvidenceContent content;

  @BeforeEach
  void setUp() throws Exception {
    cleaned = Files.createDirectories(state.resolve("evidence"));
    Files.createDirectories(cleaned.resolve(KEY).getParent());
    Files.writeString(cleaned.resolve(KEY), "synthetic");
    Files.createDirectories(state.resolve("originals").resolve(TENANT).resolve(UPLOAD));
    Files.writeString(state.resolve("originals").resolve(KEY), "original");
    content = new LocalEvidenceContent(profiles("local"), cleaned.toString());
  }

  private static MockEnvironment profiles(String... active) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(active);
    return environment;
  }

  @Test
  void refusesProfilesOtherThanLocalAndTest() {
    assertThatThrownBy(() -> new LocalEvidenceContent(profiles("prod"), cleaned.toString()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void readsOnlyFilesOfTheFolder() throws Exception {
    assertThat(content.read(KEY)).isEqualTo("synthetic".getBytes(StandardCharsets.UTF_8));
    for (String key :
        List.of(
            "../originals/" + KEY,
            TENANT + "/" + UPLOAD + "/../" + UPLOAD + "/cleaned.json",
            "/" + KEY,
            TENANT + "/" + UPLOAD + "/.meta",
            TENANT + "/" + UPLOAD + "/none",
            cleaned.resolve(KEY).toString(),
            "")) {
      assertThatThrownBy(() -> content.read(key))
          .as(key)
          .isInstanceOf(EvidenceContent.Unavailable.class);
    }
    EvidenceContent unset = new LocalEvidenceContent(profiles("local"), "");
    assertThatThrownBy(() -> unset.read(KEY)).isInstanceOf(EvidenceContent.Unavailable.class);
  }

  @Test
  void followsNoLinks() throws Exception {
    Path original = state.resolve("originals").resolve(KEY);
    Files.createSymbolicLink(cleaned.resolve(KEY).resolveSibling("link"), original);
    assertThatThrownBy(() -> content.read(TENANT + "/" + UPLOAD + "/link"))
        .isInstanceOf(EvidenceContent.Unavailable.class);
    String other = "30000000-0000-4000-8000-000000000001";
    Files.createSymbolicLink(cleaned.resolve(TENANT).resolve(other), original.getParent());
    assertThatThrownBy(() -> content.read(TENANT + "/" + other + "/cleaned.json"))
        .isInstanceOf(EvidenceContent.Unavailable.class);
  }

  @Test
  void refusesLargeFiles() throws Exception {
    Files.write(cleaned.resolve(KEY), new byte[EvidenceContent.MAX_BYTES + 1]);
    assertThatThrownBy(() -> content.read(KEY)).isInstanceOf(EvidenceContent.Unavailable.class);
  }

  @Test
  void everyFormatBecomesTextInPages() {
    JsonMapper json = JsonMapper.builder().build();
    String document =
        """
        {"format":"zip","units":[
          {"name":"a.txt","format":"text","content":"<b>one</b>"},
          {"name":"b.csv","format":"csv","content":[["k","v"],["x","1"]]},
          {"name":"c.xml","format":"xml","content":[{"a/b":"2"}]},
          {"name":"d.json","format":"json","content":{"n":3}}]}
        """;
    assertThat(CleanedText.pages(json, document.getBytes(StandardCharsets.UTF_8)))
        .singleElement()
        .satisfies(text ->
            assertThat(text)
                .contains("[a.txt]\n<b>one</b>", "k | v\nx | 1", "a/b: 2", "\"n\" : 3"));
    String line = "0123456789\n";
    String longText = line.repeat(5000) + "😀".repeat(CleanedText.PAGE);
    byte[] bytes =
        json.writeValueAsBytes(
            java.util.Map.of(
                "format",
                "text",
                "units",
                List.of(java.util.Map.of("name", "a", "format", "text", "content", longText))));
    List<String> pages = CleanedText.pages(json, bytes);
    assertThat(String.join("", pages)).isEqualTo(longText);
    assertThat(pages)
        .allSatisfy(p -> {
          assertThat(p.length()).isBetween(1, CleanedText.PAGE);
          assertThat(Character.isLowSurrogate(p.charAt(0))).isFalse();
        });
    assertThatThrownBy(() -> CleanedText.pages(json, "{}".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> CleanedText.pages(json, "%PDF".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
