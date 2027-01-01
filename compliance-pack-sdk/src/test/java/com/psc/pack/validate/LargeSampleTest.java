package com.psc.pack.validate;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.pack.TestPacks;
import com.psc.pack.bundle.Bundle;
import com.psc.pack.rules.RulesRuntime;
import com.psc.pack.schema.PackSchemas;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/** The generated pack with 300 invented requirements ({@code compliance-packs/large-sample}). */
class LargeSampleTest {

  /** Of the bundle. A wanted change of the generator changes it; another computer must not. */
  private static final String SHA256 =
      "7f259beadb6cb7680de0cda451a01432807cb0f44c2c2fa7cb44e26552a8ad12";

  @TempDir Path temp;

  @Test
  void itIsValidAndTheSameInEveryRun() throws Exception {
    PackContent pack = TestPacks.large(temp.resolve("one"));
    RulesRuntime runtime = RulesRuntime.forVersion(RulesRuntime.CURRENT);

    assertThat(new PackValidator(new PackSchemas()).validate(pack, TestPacks.register())).isEmpty();
    assertThat(PackChecks.lint(pack, runtime)).isEmpty();
    assertThat(PackChecks.test(pack, runtime)).isEmpty();
    assertThat(Bundle.build(TestPacks.large(temp.resolve("two")))).isEqualTo(Bundle.build(pack));
    assertThat(Bundle.sha256Hex(Bundle.build(pack))).isEqualTo(SHA256);
  }

  @Test
  void itIsLargeAndNoTwoRequirementsSayTheSame() throws Exception {
    PackContent pack = TestPacks.large(temp);
    List<JsonNode> assessable =
        pack.files()
            .get("catalogue.json")
            .path("requirements")
            .valueStream()
            .filter(r -> r.path("assessable").asBoolean(true))
            .toList();

    assertThat(assessable).hasSize(300);
    assertThat(assessable.stream().filter(r -> r.path("critical").asBoolean())).hasSize(69);
    assertThat(assessable.stream().map(r -> r.path("normativeText").asString()))
        .doesNotHaveDuplicates();
    Set<String> methods = new HashSet<>();
    Stream<JsonNode> procedures =
        assessable.stream().flatMap(r -> r.path("testingProcedures").valueStream());
    procedures.forEach(p -> p.path("procedureTypes").forEach(t -> methods.add(t.asString())));
    assertThat(methods)
        .containsExactlyInAnyOrder(
            "document_review", "configuration_evidence", "interview", "observation", "test");
  }

  @Test
  void aRequirementWithoutItsRulesIsFound() throws Exception {
    PackContent pack =
        TestPacks.edit(
            TestPacks.large(temp),
            "manifest.json",
            m -> {
              ArrayNode rules = (ArrayNode) m.path("contents").path("rules");
              for (int i = rules.size() - 1; i >= 0; i--) {
                if (rules.get(i).asString().equals("rules/sufficiency-7.3.2.json")) {
                  rules.remove(i);
                }
              }
              return m;
            });

    assertThat(new PackValidator(new PackSchemas()).validate(pack, TestPacks.register()))
        .anyMatch(
            i -> i.code().equals("MISSING_RULE") && i.message().startsWith("SDL-7.3.2 has no"));
  }
}
