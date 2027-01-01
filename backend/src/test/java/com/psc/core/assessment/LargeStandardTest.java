package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * An assessment on the invented standard with 300 requirements and 500 testing procedures: nothing
 * is lost or doubled (FR-COV-01, NFR-AIQ-01), and how long the pages take. The times go to {@code
 * build/large-standard-report.json}; the limits only catch something that grows out of hand.
 */
class LargeStandardTest extends IntegrationTest {

  private static final long GENEROUS_MS = 15_000;

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private final Map<String, Long> times = new LinkedHashMap<>();
  private AssessmentWorld world;

  private interface Step<T> {
    T run() throws Exception;
  }

  private <T> T timed(String what, Step<T> step) throws Exception {
    long start = System.nanoTime();
    T result = step.run();
    times.put(what, (System.nanoTime() - start) / 1_000_000);
    return result;
  }

  @BeforeEach
  void setUp() throws Exception {
    world =
        timed(
            "installPackAndSetUpCompany",
            () ->
                new AssessmentWorld(
                    port,
                    artifacts,
                    "sds-1",
                    small ->
                        PackFixtures.renamed(
                            PackFixtures.large(),
                            "sds-large-" + UUID.randomUUID().toString().substring(0, 8))));
  }

  private JsonNode get(String path) {
    return ok(world.manager.browser().get("/api/v1/assessments/" + path));
  }

  /** What the signed catalogue says: assessable requirement to its testing procedures, in order. */
  private Map<String, List<String>> catalogue() {
    Map<String, List<String>> expected = new LinkedHashMap<>();
    for (JsonNode r : world.pack.files().get("catalogue.json").path("requirements")) {
      if (r.path("assessable").asBoolean(true)) {
        expected.put(
            r.path("requirementId").asString(),
            r.path("testingProcedures")
                .valueStream()
                .map(p -> p.path("procedureId").asString())
                .toList());
      }
    }
    return expected;
  }

  private List<String> listed(String assessment, int limit) {
    List<String> ids = new ArrayList<>();
    String cursor = null;
    do {
      JsonNode page =
          get(
              assessment
                  + "/requirements?limit="
                  + limit
                  + (cursor == null ? "" : "&cursor=" + cursor));
      assertThat(page.path("items").size()).isBetween(1, limit);
      page.path("items").forEach(i -> ids.add(i.path("requirementId").asString()));
      cursor = page.path("nextCursor").asString(null);
    } while (cursor != null);
    return ids;
  }

  @Test
  void everyRequirementAndTestingProcedureIsThereExactlyOnce() throws Exception {
    Map<String, List<String>> expected = catalogue();
    assertThat(expected).hasSize(300);
    assertThat(expected.values().stream().mapToInt(List::size).sum()).isEqualTo(500);

    String id = timed("createAssessment", () -> world.createAssessment(world.manager));
    for (int limit : new int[] {50, 200, 7}) {
      assertThat(timed("listAllPagesOf" + limit, () -> listed(id, limit)))
          .containsExactlyElementsOf(expected.keySet());
    }
    Map<String, List<String>> procedures = new LinkedHashMap<>();
    timed(
        "openEveryRequirement",
        () -> {
          for (String requirement : expected.keySet()) {
            procedures.put(
                requirement,
                get(id + "/requirements/" + requirement)
                    .path("procedures")
                    .valueStream()
                    .map(p -> p.path("procedureId").asString())
                    .toList());
          }
          return null;
        });
    assertThat(procedures).isEqualTo(expected);

    JsonNode coverage = timed("coverage", () -> get(id + "/coverage"));
    OpenApiSchemas.assertValid("Coverage", coverage);
    assertThat(coverage.path("totalRequirements").asInt()).isEqualTo(300);
    assertThat(coverage.path("undetermined").asInt()).isEqualTo(300);
    assertThat(coverage.path("unassessed").asInt()).isEqualTo(300);
    timed("progress", () -> get(id + "/progress"));
    timed("requiredTests", () -> get(id + "/required-tests"));
    timed("evidenceDefinitions", () -> get(id + "/evidence-definitions"));

    times.forEach((what, ms) -> assertThat(ms).as(what).isLessThan(GENEROUS_MS * 4));
    for (String quick : List.of("createAssessment", "listAllPagesOf50", "coverage")) {
      assertThat(times.get(quick)).as(quick).isLessThan(GENEROUS_MS);
    }
    Files.createDirectories(Path.of("build"));
    Files.writeString(
        Path.of("build/large-standard-report.json"),
        Passkey.json().writeValueAsString(Map.of("milliseconds", times)));
  }

  /** As a superuser with the triggers off: no role of the product can do this. */
  private static void forced(List<String> tables, String sql, Object... args) {
    tables.forEach(t -> Fixtures.exec("ALTER TABLE psc." + t + " DISABLE TRIGGER USER"));
    try {
      Fixtures.exec(sql, args);
    } finally {
      tables.forEach(t -> Fixtures.exec("ALTER TABLE psc." + t + " ENABLE TRIGGER USER"));
    }
  }

  private void assertNoAssessment() {
    HttpResponse<String> refused =
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments",
                "{\"environmentId\":\""
                    + world.environmentId
                    + "\",\"packIds\":[\""
                    + world.packId
                    + "\"],\"name\":\"Incomplete\"}");
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
    assertThat(refused.body()).contains("PACK_INTEGRITY_FAILED");
  }

  private static final String OF_PACK =
      " WHERE pack_version_id = (SELECT id FROM psc.pack_version WHERE pack_id = ?) AND ";

  @Test
  void withoutOneTestingProcedureThePackIsNotUsed() {
    forced(
        List.of("testing_procedure"),
        "DELETE FROM psc.testing_procedure" + OF_PACK + "procedure_id = 'SDL-7.3.2.a'",
        world.packId);
    assertNoAssessment();
  }

  @Test
  void withoutOneRequirementThePackIsNotUsed() {
    forced(
        List.of("testing_procedure"),
        "DELETE FROM psc.testing_procedure" + OF_PACK + "requirement_id = 'SDL-7.3.2'",
        world.packId);
    forced(
        List.of("requirement"),
        "DELETE FROM psc.requirement" + OF_PACK + "requirement_id = 'SDL-7.3.2'",
        world.packId);
    assertNoAssessment();
  }

  @Test
  void noRequirementCanBeTakenOutOfAnAssessment() throws Exception {
    String id = world.createAssessment(world.manager);
    String delete =
        "DELETE FROM psc.requirement_status WHERE requirement_id = 'SDL-7.3.2' AND version_id ="
            + " (SELECT id FROM psc.assessment_version WHERE assessment_id = '"
            + id
            + "')";
    try (Connection app = Fixtures.asApp();
        Connection superuser = Fixtures.superuser()) {
      assertThatThrownBy(() -> app.createStatement().execute(delete))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("permission denied");
      assertThatThrownBy(() -> superuser.createStatement().execute(delete))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("append_only");
    }
    assertThat(listed(id, 200)).containsExactlyElementsOf(catalogue().keySet());
  }
}
