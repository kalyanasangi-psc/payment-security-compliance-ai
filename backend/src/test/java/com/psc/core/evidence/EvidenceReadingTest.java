package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.bound;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Reading evidence and recording what it shows (V27, ADR-0025 amendment 2): who may, what counts,
 * and what it takes until a requirement is satisfied. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class EvidenceReadingTest extends IntegrationTest {

  private static final String KEYREV = "SDS-EV-KEYREV"; // SDS-1.2: T2, document review, 365 days
  private static final String ENC = "SDS-EV-ENC"; // SDS-1.1: T4, critical
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
  private static final String CLEANED =
      "{\"format\":\"csv\",\"units\":[{\"name\":\"key-review.csv\",\"format\":\"csv\","
          + "\"content\":[[\"key\",\"reviewed\"],[\"demo-1\",\"yes\"]]}]}";

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private Actor contributor;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    contributor = world.actor("evidence_contributor");
  }

  // ---------- Steps ----------

  private UUID evidence(String... requirementIds) {
    return EvidenceFlow.readable(
        intake, contributor, world.tenant.id(), assessmentId, CLEANED, requirementIds);
  }

  private static Path fileOf(UUID evidenceId) {
    return CLEANED_FILES.resolve(
        Fixtures.text(
            "SELECT object_key FROM psc.evidence_version WHERE evidence_id = ?", evidenceId));
  }

  private static HttpResponse<String> open(Actor by, UUID evidenceId) {
    return by.browser().get("/api/v1/evidence/records/" + evidenceId + "/content");
  }

  private static Map<String, Object> answers(String definition, LocalDate date, Object answers) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("evidenceVersion", 1);
    body.put("definitionId", definition);
    body.put("evidenceDate", date.toString());
    body.put("procedureTypes", List.of("document_review"));
    body.put("answers", answers);
    return body;
  }

  private static Map<String, Object> performed(LocalDate date, boolean value) {
    return answers(KEYREV, date, Map.of("performed", value));
  }

  private static HttpResponse<String> record(Actor by, UUID evidenceId, Map<String, Object> body) {
    return by.browser()
        .post(
            "/api/v1/evidence/records/" + evidenceId + "/readings",
            Passkey.json().writeValueAsString(body));
  }

  private static JsonNode recorded(Actor by, UUID evidenceId, Map<String, Object> body) {
    HttpResponse<String> response = record(by, evidenceId, body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return Json.read(response.body());
  }

  private HttpResponse<String> propose(
      Actor by, String requirementId, String dimension, String value, UUID... cited) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("dimension", dimension);
    body.put("proposedValue", value);
    body.put("rationale", "Checked against the uploaded file.");
    body.put("evidenceIds", List.of(cited));
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessmentId + "/requirements/" + requirementId + "/proposals",
            Passkey.json().writeValueAsString(body),
            Map.of(
                "If-Match", requirement(by, assessmentId, requirementId).path("etag").asString()));
  }

  private void applies(String requirementId) {
    ok(propose(world.manager, requirementId, "applicability", "applicable"));
  }

  /** Proposes that the evidence is sufficient; returns the first reason if Core lowered it. */
  private String judge(String requirementId, UUID... cited) {
    JsonNode verdict =
        ok(propose(world.assessor, requirementId, "evidenceValidation", "sufficient", cited));
    if ("sufficient".equals(verdict.path("resultingValue").asString())) {
      return "sufficient";
    }
    assertThat(verdict.path("resultingValue").asString()).isEqualTo("insufficient");
    return verdict.path("violations").get(0).path("code").asString();
  }

  private HttpResponse<String> accept(Actor by, String requirementId) {
    String etag = requirement(by, assessmentId, requirementId).path("etag").asString();
    String body = "{\"decision\":\"accept\"}";
    return by.browser()
        .post(
            "/api/v1/assessments/"
                + assessmentId
                + "/requirements/"
                + requirementId
                + "/acceptance",
            body,
            Map.of(
                "If-Match",
                etag,
                "X-Step-Up-Assertion",
                by.key()
                    .approve(
                        by.browser(),
                        "acceptRequirementConclusion",
                        "requirement_status",
                        assessmentId + ":" + requirementId,
                        bound(etag, body))));
  }

  /** As Core's connection would, with the signed-in user but without Core's own checks. */
  private static void insertAs(UUID user, String sql, UUID evidence) {
    try (var connection = Fixtures.superuser();
        var insert = connection.prepareStatement(sql);
        var signedIn = connection.createStatement()) {
      signedIn.execute("SELECT set_config('app.user_id', '" + user + "', false)");
      insert.setObject(1, user);
      insert.setObject(2, evidence);
      insert.executeUpdate();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  // ---------- Opening evidence ----------

  @Test
  void theCleanedTextIsShownAndEveryOpeningIsAudited() throws Exception {
    UUID evidence = evidence("SDS-1.2");
    HttpResponse<String> response = open(world.assessor, evidence);
    JsonNode page = ok(response);
    OpenApiSchemas.assertValid("EvidenceContent", page);
    assertThat(page.path("text").asString()).isEqualTo("key | reviewed\ndemo-1 | yes");
    assertThat(page.path("pages").asInt()).isEqualTo(1);
    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    assertThat(
            world
                .assessor
                .browser()
                .get("/api/v1/evidence/records/" + evidence + "/content?page=2")
                .statusCode())
        .isEqualTo(404);
    assertThat(
            Fixtures.text(
                "SELECT count(*)::text FROM psc.audit_event WHERE action = 'getEvidenceContent'"
                    + " AND outcome = 'success' AND subject_id = ?",
                evidence.toString()))
        .isEqualTo("1");
  }

  @Test
  void aFileThatIsNotTheCheckedOneIsNotShown() throws Exception {
    UUID evidence = evidence("SDS-1.2");
    Files.writeString(fileOf(evidence), CLEANED.replace("yes", "no"));
    HttpResponse<String> changed = open(world.assessor, evidence);
    assertThat(changed.statusCode()).isEqualTo(409);
    assertThat(code(changed)).isEqualTo("EVIDENCE_CHANGED");
    assertThat(changed.body()).doesNotContain("demo-1");
    Files.delete(fileOf(evidence));
    assertThat(code(open(world.assessor, evidence))).isEqualTo("EVIDENCE_UNAVAILABLE");
    // Nobody records what a file shows that cannot be opened.
    assertThat(code(record(world.assessor, evidence, performed(TODAY, true))))
        .isEqualTo("EVIDENCE_UNAVAILABLE");
    assertThat(
            Fixtures.text(
                "SELECT count(*)::text FROM psc.audit_event WHERE action = 'getEvidenceContent'"
                    + " AND outcome = 'denied' AND subject_id = ?",
                evidence.toString()))
        .isEqualTo("2");
  }

  @Test
  void onlyReadersOfTheProductOpenEvidence() throws Exception {
    UUID evidence = evidence("SDS-1.2");
    String ofRequirement = "/api/v1/assessments/" + assessmentId + "/requirements/SDS-1.2/evidence";
    for (Actor reader :
        List.of(
            world.manager,
            world.owner,
            world.assessor,
            world.actor("security_manager"),
            world.actor("external_assessor"))) {
      assertThat(open(reader, evidence).statusCode()).isEqualTo(200);
      assertThat(reader.browser().get(ofRequirement).statusCode()).isEqualTo(200);
    }
    for (Actor other : List.of(world.admin, contributor, world.actor("readonly_auditor"))) {
      assertThat(open(other, evidence).statusCode()).isEqualTo(403);
      assertThat(other.browser().get(ofRequirement).statusCode()).isEqualTo(403);
    }
    for (Actor other : List.of(world.manager, world.owner, world.admin, contributor)) {
      assertThat(record(other, evidence, performed(TODAY, true)).statusCode()).isEqualTo(403);
    }
    // Another company, and an assessor of another product of the same company.
    Actor stranger = new AssessmentWorld(port, artifacts, "sds-1").assessor;
    Actor elsewhere = world.actor("internal_assessor");
    Fixtures.exec(
        "UPDATE psc.membership SET scope = ?::jsonb WHERE user_id = ?",
        "{\"type\":\"products\",\"productIds\":[\"" + UUID.randomUUID() + "\"]}",
        elsewhere.userId());
    for (Actor outside : List.of(stranger, elsewhere)) {
      assertThat(open(outside, evidence).statusCode()).isEqualTo(404);
      assertThat(outside.browser().get(ofRequirement).statusCode()).isEqualTo(404);
      assertThat(record(outside, evidence, performed(TODAY, true)).statusCode()).isEqualTo(404);
    }
  }

  // ---------- Recording ----------

  @Test
  void onlyAnswersToTheQuestionsOfThePackAreStored() throws Exception {
    UUID evidence = evidence("SDS-1.2");
    Actor by = world.assessor;
    assertThat(code(record(by, evidence, answers(KEYREV, TODAY, Map.of("other", true)))))
        .isEqualTo("INVALID_READING");
    assertThat(code(record(by, evidence, answers(KEYREV, TODAY, Map.of("performed", 1)))))
        .isEqualTo("INVALID_READING");
    // Text would copy content of the evidence.
    assertThat(code(record(by, evidence, answers(KEYREV, TODAY, Map.of("performed", "yes")))))
        .isEqualTo("INVALID_READING");
    assertThat(record(by, evidence, answers(KEYREV, TODAY, Map.of())).statusCode()).isEqualTo(400);
    assertThat(code(record(by, evidence, performed(TODAY.plusDays(3), true))))
        .isEqualTo("INVALID_READING");
    assertThat(code(record(by, evidence, answers("SDS-EV-NONE", TODAY, Map.of("performed", true)))))
        .isEqualTo("INVALID_READING");
    // Evidence of SDS-1.2 does not answer the questions about SDS-1.1.
    assertThat(code(record(by, evidence, answers(ENC, TODAY, Map.of("encrypted", true)))))
        .isEqualTo("INVALID_READING");
    Map<String, Object> interview = performed(TODAY, true);
    interview.put("procedureTypes", List.of("interview"));
    assertThat(record(by, evidence, interview).statusCode()).isEqualTo(400);
    Map<String, Object> older = performed(TODAY, true);
    older.put("evidenceVersion", 2);
    assertThat(code(record(by, evidence, older))).isEqualTo("EVIDENCE_SUPERSEDED");
    assertThat(
            Fixtures.text(
                "SELECT count(*)::text FROM psc.evidence_reading WHERE recorded_by = ?",
                by.userId()))
        .isEqualTo("0");
  }

  @Test
  void whoContributedTheEvidenceDoesNotRecordWhatItShows() throws Exception {
    contributor = world.assessor;
    UUID evidence = evidence("SDS-1.2");
    HttpResponse<String> own = record(world.assessor, evidence, performed(TODAY, true));
    assertThat(own.statusCode()).isEqualTo(403);
    assertThat(code(own)).isEqualTo("EVIDENCE_READING_OWN");
    // The database refuses it as well, and answers never change.
    String insert =
        "INSERT INTO psc.evidence_reading (id, tenant_id, evidence_version_id, version_id,"
            + " definition_id, fact_key, requirement_ids, answers, procedure_types, evidence_date,"
            + " recorded_by) SELECT gen_random_uuid(), m.tenant_id, m.evidence_version_id,"
            + " m.version_id, 'D', 'k', ARRAY['SDS-1.2'], '{\"a\": %s}', ARRAY['document_review'],"
            + " current_date, ? FROM psc.evidence_mapping m JOIN psc.evidence_version v"
            + " ON v.id = m.evidence_version_id WHERE v.evidence_id = ?";
    assertThatThrownBy(() -> insertAs(world.assessor.userId(), insert.formatted("true"), evidence))
        .hasStackTraceContaining("evidence_reading_own");
    assertThatThrownBy(
            () -> insertAs(world.assessor2.userId(), insert.formatted("\"text\""), evidence))
        .hasStackTraceContaining("evidence_reading_invalid");
    // A number long enough for a card number, and somebody else's name.
    assertThatThrownBy(
            () -> insertAs(world.assessor2.userId(), insert.formatted("1234567890"), evidence))
        .hasStackTraceContaining("evidence_reading_invalid");
    assertThatThrownBy(
            () -> Fixtures.exec(insert.formatted("true"), world.assessor2.userId(), evidence))
        .hasStackTraceContaining("actor_mismatch");
    recorded(world.assessor2, evidence, performed(TODAY, true));
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_reading SET answers = '{\"performed\": false}'"
                    + " WHERE recorded_by = ?",
                world.assessor2.userId()))
        .hasStackTraceContaining("append_only");
  }

  // ---------- What it takes ----------

  @Test
  void aRequirementIsSatisfiedOnlyWithAllConditions() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    UUID other = evidence("SDS-1.2");
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("GUARDRAIL_G2_NO_EVIDENCE_FACTS");
    recorded(world.assessor, evidence, performed(TODAY.minusDays(366), true));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("GUARDRAIL_G2_EVIDENCE_TOO_OLD");
    recorded(world.assessor, evidence, performed(TODAY.minusDays(10), false));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("GUARDRAIL_G2_SUFFICIENCY_NOT_MET");
    Map<String, Object> checkedOtherwise = performed(TODAY.minusDays(10), true);
    checkedOtherwise.put("procedureTypes", List.of("configuration_evidence"));
    recorded(world.assessor, evidence, checkedOtherwise);
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("GUARDRAIL_G3_PROCEDURES_MISSING");
    recorded(world.assessor, evidence, performed(TODAY.minusDays(365), true));
    assertThat(judge("SDS-1.2", other)).isEqualTo("GUARDRAIL_G2_EVIDENCE_NOT_CITED");
    recorded(world.assessor, other, performed(TODAY, false));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("GUARDRAIL_G2_ANSWERS_CONTRADICT");
    recorded(world.assessor, other, performed(TODAY, true));
    // Not satisfied before the evidence is found sufficient.
    assertThat(
            ok(propose(world.assessor, "SDS-1.2", "finding", "satisfied", evidence))
                .path("resultingValue")
                .asString())
        .isEqualTo("insufficient_evidence");
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("sufficient");
    assertThat(
            ok(propose(world.assessor, "SDS-1.2", "finding", "satisfied", evidence))
                .path("resultingValue")
                .asString())
        .isEqualTo("satisfied");
    HttpResponse<String> own = accept(world.assessor, "SDS-1.2");
    assertThat(own.statusCode()).isEqualTo(403);
    assertThat(accept(world.assessor2, "SDS-1.2").statusCode()).isEqualTo(200);
    JsonNode page =
        ok(
            world
                .owner
                .browser()
                .get("/api/v1/assessments/" + assessmentId + "/requirements/SDS-1.2"));
    assertThat(page.path("changes").get(0).path("dimension").asString())
        .isEqualTo("humanAcceptance");
    assertThat(page.path("status").path("humanAcceptance").path("acceptedBy").asString())
        .isEqualTo(world.assessor2.userId().toString());
    assertThat(page.path("changes").get(0).path("to").asString()).isEqualTo("accepted");

    JsonNode view =
        ok(
            world
                .owner
                .browser()
                .get("/api/v1/assessments/" + assessmentId + "/requirements/SDS-1.2/evidence"));
    OpenApiSchemas.assertValid("RequirementEvidence", view);
    assertThat(view.path("items").size()).isEqualTo(2);
    assertThat(view.path("items").get(1).path("readings").size()).isEqualTo(1);
    assertThat(view.path("definitions").get(0).path("questions").get(0).path("fact").asString())
        .isEqualTo("performed");
  }

  @Test
  void whoRecordedAnAnswerDoesNotAcceptTheConclusion() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    recorded(world.assessor2, evidence, performed(TODAY, false));
    // Stays conflicted although a colleague's later answer took the place of theirs.
    recorded(world.assessor, evidence, performed(TODAY, true));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("sufficient");
    ok(propose(world.assessor, "SDS-1.2", "finding", "satisfied", evidence));
    HttpResponse<String> response = accept(world.assessor2, "SDS-1.2");
    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(code(response)).isEqualTo("GUARDRAIL_G15_SOD_EVIDENCE_CONTRIBUTOR");
    assertThat(accept(world.manager2, "SDS-1.2").statusCode()).isEqualTo(200);
  }

  @Test
  void aCriticalRequirementStaysOpen() throws Exception {
    applies("SDS-1.1");
    UUID evidence = evidence("SDS-1.1");
    Map<String, Object> body = answers(ENC, TODAY, Map.of("encrypted", true));
    body.put("procedureTypes", List.of("configuration_evidence", "document_review"));
    recorded(world.assessor, evidence, body);
    assertThat(judge("SDS-1.1", evidence)).isEqualTo("GUARDRAIL_G3_TRUST_TOO_LOW");
    assertThat(
            ok(propose(world.assessor, "SDS-1.1", "finding", "satisfied", evidence))
                .path("resultingValue")
                .asString())
        .isNotEqualTo("satisfied");
  }

  @Test
  void aNewAnswerReopensASatisfiedRequirement() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    recorded(world.assessor, evidence, performed(TODAY, true));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("sufficient");
    ok(propose(world.assessor, "SDS-1.2", "finding", "satisfied", evidence));
    assertThat(accept(world.assessor2, "SDS-1.2").statusCode()).isEqualTo(200);
    JsonNode result = recorded(world.assessor2, evidence, performed(TODAY, false));
    assertThat(result.path("reopened").get(0).asString()).isEqualTo("SDS-1.2");
    JsonNode now = requirement(world.assessor, assessmentId, "SDS-1.2");
    assertThat(now.path("evidenceValidation").asString()).isEqualTo("not_validated");
    assertThat(now.path("finding").asString()).isNotEqualTo("satisfied");
    assertThat(now.path("approval").asString()).isNotEqualTo("accepted");
  }

  @Test
  void anAnswerAndAConclusionAtTheSameTimeNeverLeaveAStaleResult() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    for (int i = 0; i < 5; i++) {
      recorded(world.assessor, evidence, performed(TODAY, true));
      var no =
          CompletableFuture.supplyAsync(
              () -> record(world.assessor2, evidence, performed(TODAY, false)));
      var judged =
          CompletableFuture.supplyAsync(() ->
              propose(world.assessor, "SDS-1.2", "evidenceValidation", "sufficient", evidence));
      assertThat(no.join().statusCode()).as(no.join().body()).isEqualTo(201);
      assertThat(judged.join().statusCode()).as(judged.join().body()).isIn(200, 412);
      assertThat(
              requirement(world.assessor, assessmentId, "SDS-1.2")
                  .path("evidenceValidation")
                  .asString())
          .isNotEqualTo("sufficient");
    }
  }

  @Test
  void aClosedVersionTakesNoAnswers() throws Exception {
    UUID evidence = evidence("SDS-1.2");
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'cancelled', immutable_at = now(),"
            + " closed_reason = 'cancelled' WHERE assessment_id = ?::uuid",
        assessmentId);
    assertThat(code(record(world.assessor, evidence, performed(TODAY, true))))
        .isEqualTo("VERSION_IMMUTABLE");
    // Reading stays possible.
    assertThat(open(world.assessor, evidence).statusCode()).isEqualTo(200);
  }

  /** Evidence grows too old without any change; the completion looks again (review M4). */
  @Test
  void evidenceThatIsTooOldByNowBlocksTheCompletion() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    recorded(world.assessor, evidence, performed(TODAY, true));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("sufficient");
    ok(propose(world.assessor, "SDS-1.2", "finding", "satisfied", evidence));
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'final_review'"
            + " WHERE assessment_id = ?::uuid",
        assessmentId);
    assertThat(completionBlockers()).doesNotContain("GUARDRAIL_G12_EVIDENCE_OUTDATED");
    // Time cannot pass in a test, so the stored date moves instead, without the append-only
    // trigger.
    try (var connection = Fixtures.superuser();
        var statement = connection.createStatement()) {
      statement.execute("SET session_replication_role = replica");
      statement.execute(
          "UPDATE psc.evidence_reading SET evidence_date = evidence_date - 366 WHERE recorded_by = '"
              + world.assessor.userId()
              + "'");
    }
    assertThat(completionBlockers()).contains("GUARDRAIL_G12_EVIDENCE_OUTDATED");
  }

  @Test
  void answersAboutAReplacedVersionDoNotCount() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    recorded(world.assessor, evidence, performed(1, true));
    replaced(evidence);
    assertThat(judge("SDS-1.2", evidence)).isNotEqualTo("sufficient");
    recorded(world.assessor, evidence, performed(2, true));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("sufficient");
  }

  /** Newer evidence: also a conclusion it would still support has to be made again (M6 review). */
  @Test
  void aConclusionOnReplacedEvidenceBlocksTheCompletionUntilItIsMadeAgain() throws Exception {
    applies("SDS-1.2");
    UUID evidence = evidence("SDS-1.2");
    String code = "GUARDRAIL_G12_EVIDENCE_REPLACED";
    recorded(world.assessor, evidence, performed(1, true));
    assertThat(judge("SDS-1.2", evidence)).isEqualTo("sufficient");
    ok(propose(world.assessor, "SDS-1.2", "finding", "satisfied", evidence));
    assertThat(concluded()).doesNotContain(code);
    replaced(evidence);
    assertThat(concluded()).contains(code);
    // Recording what the new version shows takes a satisfied conclusion back, also if it fits.
    recorded(world.assessor2, evidence, performed(2, true));
    assertThat(requirement(world.assessor, assessmentId, "SDS-1.2").path("finding").asString())
        .isNotEqualTo("satisfied");

    // A failure stays until somebody concludes again.
    recorded(world.assessor2, evidence, performed(2, false));
    ok(propose(world.assessor, "SDS-1.2", "finding", "not_satisfied", evidence));
    assertThat(concluded()).doesNotContain(code);
    replaced(evidence);
    recorded(world.assessor2, evidence, performed(3, false));
    assertThat(concluded()).contains(code);
    ok(propose(world.assessor, "SDS-1.2", "finding", "not_satisfied", evidence));
    assertThat(concluded()).doesNotContain(code);
  }

  private static Map<String, Object> performed(int version, boolean value) {
    Map<String, Object> body = performed(TODAY, value);
    body.put("evidenceVersion", version);
    return body;
  }

  private void replaced(UUID evidence) {
    HttpResponse<String> response =
        EvidenceFlow.replace(world.manager, assessmentId, evidence, "SDS-1.2");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    UUID upload = UUID.fromString(Json.read(response.body()).path("uploadId").asString());
    assertThat(EvidenceFlow.readable(intake, world.tenant.id(), upload, CLEANED))
        .isEqualTo(evidence);
  }

  /** What would block the completion, asked in the state in which it is asked. */
  private List<String> concluded() {
    String before =
        Fixtures.text(
            "SELECT lifecycle_state FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessmentId);
    String set =
        "UPDATE psc.assessment_version SET lifecycle_state = ? WHERE assessment_id = ?::uuid";
    Fixtures.exec(set, "final_review", assessmentId);
    List<String> blockers = completionBlockers();
    Fixtures.exec(set, before, assessmentId);
    return blockers;
  }

  private List<String> completionBlockers() {
    return ok(world.manager.browser().get("/api/v1/assessments/" + assessmentId + "/progress"))
        .path("nextSteps")
        .get(0)
        .path("blocking")
        .valueStream()
        .map(b -> b.path("code").asString())
        .toList();
  }
}
