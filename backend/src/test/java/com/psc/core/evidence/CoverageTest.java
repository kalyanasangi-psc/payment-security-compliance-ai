package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.pack.validate.PackContent;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * The counters of FR-COV-02, compared with a count of the files of the sample pack that uses none
 * of Core's code. Synthetic data only.
 */
class CoverageTest extends IntegrationTest {

  /** What is null before the planning begins. */
  private static final List<String> PLANNED =
      List.of(
          "requiredEvidence",
          "collectedEvidence",
          "validatedEvidence",
          "requiredTests",
          "completedTests",
          "blockedTests",
          "requiredInterviews",
          "heldInterviews",
          "requiredObservations",
          "madeObservations",
          "requiredSpecialistReviews");

  /** Only its requirement has evidence, from {@link AssessmentWorld#evidence}. */
  private static final String LAST = "SDS-2.3";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String id;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1", CoverageTest::withObservation);
    id = world.createAssessment(world.manager);
  }

  /** The whole sample pack, which asks for no observation yet, with two of them. */
  private static PackContent withObservation(PackContent pack) {
    return PackFixtures.edit(
        pack,
        "catalogue.json",
        c -> {
          for (JsonNode r : c.path("requirements")) {
            if (Set.of("SDS-1.2", "SDS-2.1").contains(r.path("requirementId").asString())) {
              ((ArrayNode) r.path("testingProcedures").get(0).path("procedureTypes"))
                  .add("observation");
            }
          }
          return c;
        });
  }

  private JsonNode coverage() {
    JsonNode coverage = ok(world.manager.browser().get("/api/v1/assessments/" + id + "/coverage"));
    OpenApiSchemas.assertValid("Coverage", coverage);
    return coverage;
  }

  private Stream<JsonNode> requirements(Set<String> without) {
    return world
        .pack
        .files()
        .get("catalogue.json")
        .path("requirements")
        .valueStream()
        .filter(r -> r.path("assessable").asBoolean(true))
        .filter(r -> !without.contains(r.path("requirementId").asString()));
  }

  private static boolean names(JsonNode list, String wanted) {
    return list.valueStream().anyMatch(n -> wanted.equals(n.asString()));
  }

  /** Entries of a requirement; only those that need a review if asked. */
  private long entries(JsonNode requirement, boolean reviewed) {
    long entries = 0;
    for (JsonNode procedure : requirement.path("testingProcedures")) {
      List<JsonNode> definitions =
          world
              .pack
              .files()
              .get("evidence-definitions.json")
              .path("definitions")
              .valueStream()
              .filter(d ->
                  names(d.path("testingProcedureIds"), procedure.path("procedureId").asString()))
              .toList();
      entries +=
          reviewed
              ? definitions.stream()
                  .filter(d -> d.path("humanReview").path("required").asBoolean())
                  .count()
              : Math.max(1, definitions.size());
    }
    return entries;
  }

  private long procedures(Set<String> without, String type) {
    return requirements(without)
        .flatMap(r -> r.path("testingProcedures").valueStream())
        .filter(p -> names(p.path("procedureTypes"), type))
        .count();
  }

  private long tested(Set<String> without) {
    Set<String> tested = new TreeSet<>();
    world
        .pack
        .files()
        .get("test-definitions.json")
        .path("tests")
        .forEach(t -> t.path("applicableRequirements").forEach(r -> tested.add(r.asString())));
    tested.removeAll(without);
    return tested.size();
  }

  private void agreesWithThePack(JsonNode coverage, Set<String> without) {
    Map<String, Long> expected =
        Map.of(
            "totalRequirements", requirements(Set.of()).count(),
            "applicable", requirements(without).count(),
            "notApplicable", (long) without.size(),
            "requiredEvidence", requirements(without).mapToLong(r -> entries(r, false)).sum(),
            "requiredSpecialistReviews",
                requirements(without).mapToLong(r -> entries(r, true)).sum(),
            "requiredInterviews", procedures(without, "interview"),
            "requiredObservations", procedures(without, "observation"),
            "requiredTests", tested(without));
    expected.forEach((counter, count) ->
        assertThat(coverage.path(counter).asLong(-1)).as(counter).isEqualTo(count));
  }

  private void counts(String counter, int value) {
    assertThat(coverage().path(counter).asInt(-1)).as(counter).isEqualTo(value);
  }

  private String fieldwork(Actor by, String method, String requirement, String replaces) {
    Map<String, Object> body = new java.util.LinkedHashMap<>();
    body.put("method", method);
    body.put("heldOn", LocalDate.now(ZoneOffset.UTC).toString());
    body.put("role", "Operations");
    body.put("summary", "As described.");
    body.put(
        "procedures",
        List.of(Map.of("requirementId", requirement, "procedureId", requirement + ".a")));
    body.put("replaces", replaces);
    return created(
            by.browser()
                .post(
                    "/api/v1/assessments/" + id + "/fieldwork",
                    Passkey.json().writeValueAsString(body)))
        .path("fieldworkId")
        .asString();
  }

  private void status(String requirement, String change) {
    PlannedAssessment.past(
        "UPDATE psc.requirement_status SET "
            + change
            + " WHERE tenant_id = '"
            + world.tenant.id()
            + "' AND requirement_id = '"
            + requirement
            + "'");
  }

  @Test
  void everyCounterAgreesWithThePack() {
    PlannedAssessment.toApplicability(world, id);
    JsonNode before = coverage();
    assertThat(before.path("totalRequirements").asLong()).isEqualTo(requirements(Set.of()).count());
    assertThat(before.path("undetermined").asLong()).isEqualTo(requirements(Set.of()).count());
    PLANNED.forEach(c -> assertThat(before.path(c).isNull()).as(c).isTrue());

    for (JsonNode r : PlannedAssessment.requirements(world, id)) {
      ok(
          AssessmentWorld.propose(
              world.manager,
              id,
              r.path("requirementId").asString(),
              "applicability",
              "applicable",
              PlannedAssessment.REASON));
    }
    AssessmentWorld.move(world.manager, id, "planning");
    JsonNode planned = coverage();
    agreesWithThePack(planned, Set.of());
    for (String done :
        List.of(
            "collectedEvidence",
            "validatedEvidence",
            "completedTests",
            "heldInterviews",
            "madeObservations")) {
      assertThat(planned.path(done).asInt(-1)).as(done).isZero();
    }
    // The platform has no tool of its own for one of the tests, which the requirements say too.
    assertThat(planned.path("blockedTests").asLong(-1))
        .isEqualTo(
            PlannedAssessment.requirements(world, id)
                .valueStream()
                .filter(r -> "blocked".equals(r.path("testing").asString()))
                .count());
    assertThat(planned.path("requiredInterviews").asInt()).isPositive();
    assertThat(planned.path("requiredObservations").asInt()).isEqualTo(2);
    assertThat(planned.path("requiredTests").asInt()).isEqualTo(2);

    PlannedAssessment.notApplicable(world, id, "SDS-1.2");
    JsonNode fewer = coverage();
    agreesWithThePack(fewer, Set.of("SDS-1.2"));
    for (String lower :
        List.of(
            "requiredEvidence",
            "requiredSpecialistReviews",
            "requiredInterviews",
            "requiredObservations")) {
      assertThat(fewer.path(lower).asInt()).as(lower).isLessThan(planned.path(lower).asInt());
    }
  }

  @Test
  void evidenceCountsWhileItIsCurrentAndNoDraftOfTheAi() {
    PlannedAssessment.toPlanning(world, id);
    status(LAST, "evidence_validation = 'sufficient'");
    status("SDS-1.1", "evidence_validation = 'sufficient'");
    counts("validatedEvidence", 0); // sufficient without evidence does not count
    AssessmentWorld.evidence(id, world.manager.userId());
    counts("collectedEvidence", 1);
    counts("validatedEvidence", 1);
    status(LAST, "evidence_validation = 'insufficient'");
    counts("collectedEvidence", 1);
    counts("validatedEvidence", 0);
    String trust =
        "UPDATE psc.evidence_version SET trust_level = '%s' WHERE tenant_id = '"
            + world.tenant.id()
            + "'";
    PlannedAssessment.past(trust.formatted("T0_ai_generated_draft"));
    counts("collectedEvidence", 0);
    PlannedAssessment.past(trust.formatted("T2_manual_upload"));
    world.replaceEvidence();
    counts("collectedEvidence", 0);
  }

  @Test
  void interviewsObservationsAndTestsCountOnce() {
    PlannedAssessment.toPlanning(world, id);
    String first = fieldwork(world.assessor, "interview", "SDS-1.2", null);
    fieldwork(world.assessor2, "interview", "SDS-1.2", null);
    counts("heldInterviews", 1);
    counts("madeObservations", 0);
    // Nobody asked for an interview there.
    fieldwork(world.assessor, "interview", "SDS-1.1", null);
    counts("heldInterviews", 1);
    fieldwork(world.assessor, "interview", "SDS-1.1", first);
    counts("heldInterviews", 1); // the other one still counts
    String only = fieldwork(world.assessor, "observation", "SDS-2.1", null);
    counts("madeObservations", 1);
    fieldwork(world.assessor, "observation", "SDS-1.1", only);
    counts("madeObservations", 0);

    status(LAST, "testing = 'completed'");
    status("SDS-1.1", "testing = 'blocked'");
    status("SDS-2.1", "testing = 'not_required'");
    counts("requiredTests", 2);
    counts("completedTests", 1);
    counts("blockedTests", 1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status WHERE tenant_id = ?"
                    + " AND finding <> 'not_assessed'",
                world.tenant.id()))
        .isZero();
  }
}
