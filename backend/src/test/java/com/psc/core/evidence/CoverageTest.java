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
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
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

  private static final String LAST = "SDS-2.3";

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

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

  private UUID evidence(String requirement, String request) {
    String body = EvidenceFlow.body(id, List.of(requirement), EvidenceFlow.SIZE);
    if (request != null) {
      body = body.replaceFirst("\\}$", ",\"evidenceRequestId\":\"" + request + "\"}");
    }
    JsonNode upload = created(world.manager.browser().post("/api/v1/evidence/uploads", body));
    return EvidenceFlow.accept(
        intake, world.tenant.id(), UUID.fromString(upload.path("uploadId").asString()));
  }

  private String request(String definition) {
    return created(
            world
                .manager
                .browser()
                .post(
                    "/api/v1/assessments/" + id + "/evidence-requests",
                    Passkey.json()
                        .writeValueAsString(
                            Map.of(
                                "definitionId",
                                definition,
                                "ownerUserId",
                                world.manager.userId().toString(),
                                "dueDate",
                                LocalDate.now(ZoneOffset.UTC).plusDays(7).toString(),
                                "despiteExistingEvidence",
                                true))))
        .path("evidenceRequestId")
        .asString();
  }

  /** As an assessor records them, of a day so many days ago. */
  private void answers(UUID evidence, String requirement, String definition, int daysAgo) {
    PlannedAssessment.past(
        """
        INSERT INTO psc.evidence_reading (id, tenant_id, evidence_version_id, version_id, definition_id,
            fact_key, requirement_ids, answers, procedure_types, evidence_date, recorded_by)
          SELECT gen_random_uuid(), v.tenant_id, v.id, '%s', '%s', 'x', '{%s}', '{"x": true}',
              '{document_review}', (now() AT TIME ZONE 'UTC')::date - %d, '%s'
            FROM psc.evidence_version v WHERE v.evidence_id = '%s'
        """
            .formatted(
                PlannedAssessment.versionId(id),
                definition,
                requirement,
                daysAgo,
                world.assessor.userId(),
                evidence));
  }

  private void mine(String update) {
    PlannedAssessment.past(
        "UPDATE psc."
            + update
            + (update.contains(" WHERE ") ? " AND" : " WHERE")
            + " tenant_id = '"
            + world.tenant.id()
            + "'");
  }

  @Test
  void evidenceCountsForTheDefinitionItAnswersWhileItIsCurrent() {
    PlannedAssessment.toPlanning(world, id);
    status("SDS-1.1", "evidence_validation = 'sufficient'");
    counts("validatedEvidence", 0); // sufficient without evidence does not count
    evidence("SDS-1.1", null);
    counts("collectedEvidence", 0); // for which definition is not known
    evidence("SDS-1.1", request("SDS-EV-ENC"));
    counts("collectedEvidence", 1);
    counts("validatedEvidence", 1);
    status("SDS-1.1", "evidence_validation = 'insufficient'");
    counts("collectedEvidence", 1);
    counts("validatedEvidence", 0);
    mine("evidence_version SET trust_level = 'T0_ai_generated_draft'");
    counts("collectedEvidence", 0);
    mine("evidence_version SET trust_level = 'T2_manual_upload'");
    counts("collectedEvidence", 1);
    world.replaceEvidence();
    counts("collectedEvidence", 0);
  }

  @Test
  void answersLinkEvidenceToOneDefinitionOnly() {
    PlannedAssessment.toPlanning(world, id);
    UUID both = evidence("SDS-2.1", null);
    // The requirement has two definitions, and so two entries.
    answers(both, "SDS-2.1", "SDS-EV-RULES", 0);
    counts("collectedEvidence", 1);
    answers(both, "SDS-2.1", "SDS-EV-CHANGES", 0);
    counts("collectedEvidence", 2);
    answers(both, "SDS-2.2", "SDS-EV-BUILD", 0); // no evidence of that requirement
    counts("collectedEvidence", 2);
  }

  @Test
  void evidenceOfALinkedAssessmentCountsWhileItIsAccepted() {
    PlannedAssessment.toPlanning(world, id);
    UUID shared = evidence("SDS-2.1", null);
    share(shared, "SDS-EV-RULES");
    counts("collectedEvidence", 1);
    mine(WITHDRAWN);
    counts("collectedEvidence", 0);
  }

  private static final String WITHDRAWN =
      "evidence_share SET status = 'withdrawn', withdrawn_by = offered_by, withdrawn_at = now(),"
          + " withdrawal_reason = 'x'";

  /** The evidence belongs to another assessment of the company, which lent it. */
  private void lentByAnother(UUID evidence) {
    String source = world.createAssessment(world.manager);
    mine("evidence_record SET assessment_id = '" + source + "' WHERE id = '" + evidence + "'");
  }

  @Test
  void aWithdrawnShareTakesItsAnswersAlong() {
    PlannedAssessment.toPlanning(world, id);
    UUID shared = evidence("SDS-2.1", null);
    lentByAnother(shared);
    share(shared, "SDS-EV-RULES");
    share(shared, "SDS-EV-CHANGES");
    answers(shared, "SDS-2.1", "SDS-EV-RULES", 0);
    answers(shared, "SDS-2.1", "SDS-EV-CHANGES", 0);
    counts("collectedEvidence", 2);
    mine(WITHDRAWN + " WHERE definition_id = 'SDS-EV-RULES'");
    counts("collectedEvidence", 1);
  }

  @Test
  void aClosedAssessmentKeepsWhatItCountedWhenTheLenderReplacesIt() {
    PlannedAssessment.toPlanning(world, id);
    UUID shared = evidence("SDS-2.1", null);
    lentByAnother(shared);
    share(shared, "SDS-EV-RULES");
    mine("evidence_version SET created_at = now() - interval '2 days'");
    mine(
        "assessment_version SET closed_reason = 'cancelled', immutable_at = now() - interval '1 day'"
            + " WHERE assessment_id = '"
            + id
            + "'");
    counts("collectedEvidence", 1);
    world.replaceEvidence();
    PlannedAssessment.past(
        "INSERT INTO psc.evidence_version SELECT (jsonb_populate_record(v, jsonb_build_object('id',"
            + " gen_random_uuid(), 'version_no', 2, 'upload_id', n.id, 'object_key', v.tenant_id"
            + " || '/' || n.id || '/x', 'created_at', now()))).*"
            + " FROM (SELECT gen_random_uuid() AS id) n, psc.evidence_version v WHERE v.evidence_id = '"
            + shared
            + "'");
    counts("collectedEvidence", 1);
    // Replaced before the assessment closed, it did not count.
    mine(
        "evidence_version SET created_at = now() - interval '30 hours' WHERE version_no = 2"
            + " AND evidence_id = '"
            + shared
            + "'");
    counts("collectedEvidence", 0);
    mine("evidence_version SET created_at = now() WHERE version_no = 2");
    counts("collectedEvidence", 1);
    // While it is open, only the current one counts.
    mine(
        "assessment_version SET closed_reason = NULL, immutable_at = NULL WHERE assessment_id = '"
            + id
            + "'");
    counts("collectedEvidence", 0);
    // Made by hand and without provenance, which gate 7 looks for in everything the tests stored.
    PlannedAssessment.past(
        "DELETE FROM psc.evidence_version WHERE version_no = 2 AND evidence_id = '" + shared + "'");
  }

  private void share(UUID shared, String definition) {
    PlannedAssessment.past(
        """
        INSERT INTO psc.evidence_share (id, tenant_id, evidence_id, evidence_version_id, source_assessment_id,
            assessment_id, version_id, definition_id, requirement_ids, library_version_id, control_ids,
            status, offered_by, scope_fits, age_fits, method_fits, coverage_fits, decided_by, decided_at)
          SELECT gen_random_uuid(), v.tenant_id, v.evidence_id, v.id, gen_random_uuid(), '%s', '%s',
              '%s', '{SDS-2.1}', gen_random_uuid(), '{c}', 'accepted', '%s', true, true, true,
              true, '%s', now()
            FROM psc.evidence_version v WHERE v.evidence_id = '%s'
        """
            .formatted(
                id,
                PlannedAssessment.versionId(id),
                definition,
                world.manager.userId(),
                world.assessor.userId(),
                shared));
  }

  @Test
  void whatIsOlderThanThePlanAllowsDoesNotCount() {
    PlannedAssessment.toPlanning(world, id);
    UUID file = evidence("SDS-1.1", request("SDS-EV-ENC")); // valid for 90 days
    mine("evidence_version SET created_at = now() - interval '89 days'");
    counts("collectedEvidence", 1);
    mine("evidence_version SET created_at = now() - interval '92 days'");
    counts("collectedEvidence", 0);
    mine("evidence_plan_entry SET validity_days = NULL WHERE requirement_id = 'SDS-1.1'");
    counts("collectedEvidence", 1); // nobody says how long it is valid
    mine("evidence_plan_entry SET validity_days = 90 WHERE requirement_id = 'SDS-1.1'");
    mine("evidence_version SET created_at = now()");
    answers(file, "SDS-1.1", "SDS-EV-ENC", 100);
    counts("collectedEvidence", 0); // what the assessor read there decides
    answers(file, "SDS-1.1", "SDS-EV-ENC", 90);
    counts("collectedEvidence", 1);

    fieldwork(world.assessor, "interview", "SDS-1.2", null); // valid for 365 days
    mine("fieldwork_record SET held_on = current_date - 364");
    counts("heldInterviews", 1);
    mine("fieldwork_record SET held_on = current_date - 367");
    counts("heldInterviews", 0);
    mine("evidence_plan_entry SET validity_days = NULL WHERE requirement_id = 'SDS-1.2'");
    counts("heldInterviews", 1);
    mine("evidence_plan_entry SET validity_days = 365 WHERE requirement_id = 'SDS-1.2'");
    counts("heldInterviews", 0);
    // A closed version keeps what it had on its last day.
    mine(
        "assessment_version SET closed_reason = 'cancelled', immutable_at = now() - interval '10 days'");
    counts("heldInterviews", 1);
  }

  @Test
  void interviewsObservationsAndTestsCountOnce() {
    PlannedAssessment.toPlanning(world, id);
    String first = fieldwork(world.assessor, "interview", "SDS-1.2", null);
    String other = fieldwork(world.assessor2, "interview", "SDS-1.2", null);
    counts("heldInterviews", 1);
    counts("madeObservations", 0);
    // Nobody asked for an interview there.
    fieldwork(world.assessor, "interview", "SDS-1.1", null);
    counts("heldInterviews", 1);
    fieldwork(world.assessor, "interview", "SDS-1.1", first);
    counts("heldInterviews", 1); // the other one still counts
    ok(
        world
            .assessor2
            .browser()
            .post("/api/v1/fieldwork/" + other + "/withdrawal", "{\"reason\":\"Wrong day\"}"));
    counts("heldInterviews", 0);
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
