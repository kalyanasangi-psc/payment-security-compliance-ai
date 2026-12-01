package com.psc.pack.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.pack.TestPacks;
import com.psc.pack.json.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** psc-pack exit codes 0/1/2 and JSON reports (FR-PACK-06). */
class PscPackTest {

  @TempDir Path temp;

  private record Run(int exit, JsonNode report) {}

  private static Run run(String... args) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    int exit = PscPack.run(args, new PrintStream(bytes, true, StandardCharsets.UTF_8));
    return new Run(exit, Json.parse(bytes.toString(StandardCharsets.UTF_8)));
  }

  private Path copy(String pack) throws IOException {
    Path target = temp.resolve("packs").resolve(pack);
    Path source = TestPacks.ROOT.resolve("compliance-packs").resolve(pack);
    try (Stream<Path> files = Files.walk(source)) {
      for (Path p : files.toList()) {
        Path t = target.resolve(source.relativize(p).toString());
        if (Files.isDirectory(p)) {
          Files.createDirectories(t);
        } else if (!p.getFileName().toString().startsWith(".")) {
          Files.copy(p, t);
        }
      }
    }
    Files.copy(
        TestPacks.ROOT.resolve("compliance-packs/source-register.json"),
        temp.resolve("packs/source-register.json"));
    return target;
  }

  @Test
  void passingPacksExitZero() throws Exception {
    for (String command : new String[] {"validate", "lint", "test", "compat"}) {
      Run r = run(command, copy("sds-2").toString());
      assertThat(r.exit()).as(command).isZero();
      assertThat(r.report().path("status").asString()).isEqualTo("pass");
      Files.walk(temp.resolve("packs"))
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(p -> p.toFile().delete());
    }
  }

  @Test
  void brokenPacksExitOneWithIssues() throws Exception {
    Path pack = copy("sds-1");
    Path rule = pack.resolve("rules/freshness-1.1.json");
    Files.writeString(
        rule, Files.readString(rule).replace("<= 90 ? 'pass'", "<= 90 ? 'certified'"));
    Run r = run("test", pack.toString());
    assertThat(r.exit()).isEqualTo(1);
    assertThat(r.report().path("issues").toString()).contains("REGRESSION");
  }

  @Test
  void environmentErrorsExitTwo() {
    assertThat(run("validate", temp.resolve("missing").toString()).exit()).isEqualTo(2);
    assertThat(run("nonsense", "x").exit()).isEqualTo(2);
  }

  @Test
  void bundleSignAndDiff() throws Exception {
    Path pack = copy("sds-2");
    Run bundled = run("bundle", pack.toString(), "--out", temp.resolve("out").toString());
    assertThat(bundled.exit()).isZero();
    Path bundle = Path.of(bundled.report().path("bundle").asString());
    assertThat(Files.exists(bundle)).isTrue();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream print = new PrintStream(out, true, StandardCharsets.UTF_8);
    assertThat(
            PscPackSign.run(
                new String[] {"keygen", temp.resolve("keys").toString(), "dev-1"}, print))
        .isZero();
    assertThat(
            PscPackSign.run(
                new String[] {"sign", bundle.toString(), temp.resolve("keys").toString(), "dev-1"},
                print))
        .isZero();
    assertThat(Files.exists(Path.of(bundle + ".sig"))).isTrue();
    assertThat(
            PscPackSign.run(
                new String[] {"keygen", temp.resolve("keys").toString(), "dev-1"}, print))
        .as("existing keys are never overwritten")
        .isEqualTo(2);
    assertThat(
            PscPackSign.run(
                new String[] {
                  "sign", bundle.toString(), temp.resolve("keys").toString(), "../dev-1"
                },
                print))
        .isEqualTo(2);
    Run diff = run("diff", bundle.toString(), bundle.toString());
    assertThat(diff.exit()).isZero();
    assertThat(diff.report().path("changes").size()).isZero();
  }

  @Test
  void initScaffoldsADraftThatDoesNotValidateYet() throws Exception {
    Path dir = temp.resolve("packs/new-pack");
    assertThat(run("init", dir.toString(), "--pack-id", "new-pack", "--standard", "NEW").exit())
        .isZero();
    Files.copy(
        TestPacks.ROOT.resolve("compliance-packs/source-register.json"),
        temp.resolve("packs/source-register.json"));
    assertThat(run("validate", dir.toString()).exit()).isEqualTo(1);
  }
}
