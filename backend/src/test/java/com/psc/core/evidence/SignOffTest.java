package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.report;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.notification.internal.NotificationRuns;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Operators;
import com.psc.core.support.Operators.Operator;
import com.psc.core.support.OutsideAssessors;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * An outside assessor's qualification, independence, notes and sign-off (V40, ADR-0025 amendment).
 * Synthetic data only.
 */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class SignOffTest extends IntegrationTest {

  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;
  @Autowired private AdminListener admin;
  @Autowired private NotificationRuns runs;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessment;
  private Actor guest;
  private Operator one;
  private Operator two;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessment = world.readySds1();
    nothingHandedIn();
    guest = OutsideAssessors.guest(world, assessment);
    one = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
    two = Operators.signIn(admin.port(), Operators.TENANT_OPERATORS);
  }

  // ---------- Steps ----------

  /** The rule made "insufficient" of what the assessor said; now they say it themselves. */
  private void nothingHandedIn() {
    ok(concluded("insufficient_evidence"));
  }

  private HttpResponse<String> concluded(String finding) {
    return AssessmentWorld.propose(
        world.assessor, assessment, "SDS-1.1", "finding", finding, "Nothing was handed in");
  }

  private static String code(HttpResponse<String> response) {
    JsonNode body = Json.read(response.body());
    JsonNode violations = body.path("violations");
    return violations.isEmpty()
        ? body.path("code").asString()
        : violations.valueStream().map(v -> v.path("code").asString()).toList().toString();
  }

  private String qualify(LocalDate until) {
    return OutsideAssessors.qualify(one, two, guest.userId(), world.packId, until);
  }

  private JsonNode standing(Actor by) {
    JsonNode standing =
        ok(by.browser().get("/api/v1/assessments/" + assessment + "/assessor-standing"));
    OpenApiSchemas.assertValid("AssessorStanding", standing);
    return standing;
  }

  private List<String> missing() {
    return standing(guest).path("missing").valueStream().map(JsonNode::asString).toList();
  }

  private String declaration(int versionNo) {
    return "{\"declarationVersion\":"
        + standing(guest).path("declarationVersion")
        + ",\"assessmentVersionNo\":"
        + versionNo
        + "}";
  }

  private void declare() {
    ok(
        guest
            .browser()
            .put(
                "/api/v1/assessments/" + assessment + "/independence-declaration", declaration(1)));
  }

  private JsonNode made(Actor by) {
    return read(by, created(report(by, assessment, "compliance_gap_assessment"))).path("report");
  }

  private static HttpResponse<String> sign(Actor by, JsonNode report) {
    String id = report.path("reportId").asString();
    String body = "{\"contentSha256\":\"" + report.path("contentSha256").asString() + "\"}";
    return by.browser()
        .post(
            "/api/v1/reports/" + id + "/sign-off",
            body,
            Map.of(
                "X-Step-Up-Assertion",
                by.key().approve(by.browser(), "signOffReport", "report", id, body)));
  }

  private static JsonNode read(Actor by, JsonNode report) {
    JsonNode detail = ok(by.browser().get("/api/v1/reports/" + report.path("reportId").asString()));
    OpenApiSchemas.assertValid("ReportDetail", detail);
    return detail;
  }

  private HttpResponse<String> note(Actor by, String requirement, String kind, String text) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + assessment + "/assessor-notes",
            Passkey.json()
                .writeValueAsString(
                    Map.of("requirementId", requirement, "kind", kind, "text", text)));
  }

  private long told(Actor person) {
    return ok(person.browser().get("/api/v1/notifications"))
        .path("items")
        .valueStream()
        .filter(n -> n.path("kind").asString().equals("assessor_note"))
        .count();
  }

  // ---------- Sign-off ----------

  @Test
  void aQualifiedIndependentAssessorSignsOffExactlyTheseResults() {
    JsonNode report = made(world.manager);
    assertThat(missing()).containsExactly("NOT_QUALIFIED", "NO_DECLARATION");
    assertThat(code(sign(guest, report))).isEqualTo("[NOT_QUALIFIED, NO_DECLARATION]");
    qualify(TODAY);
    assertThat(code(sign(guest, report))).isEqualTo("[NO_DECLARATION]");
    // Only for the version they were shown.
    assertThat(standing(guest).path("assessmentVersionNo").asInt()).isEqualTo(1);
    assertThat(
            code(
                guest
                    .browser()
                    .put(
                        "/api/v1/assessments/" + assessment + "/independence-declaration",
                        declaration(2))))
        .isEqualTo("VERSION_CHANGED");
    declare();
    assertThat(missing()).isEmpty();
    assertThat(read(guest, report).path("report").path("maySignOff").asBoolean()).isTrue();
    assertThat(read(world.manager, report).path("report").path("maySignOff").asBoolean()).isFalse();
    created(sign(guest, report));

    JsonNode detail = read(world.owner, report);
    JsonNode view = detail.path("report");
    assertThat(view.path("label").asString()).isEqualTo("qualified_assessor_reviewed");
    assertThat(view.path("signOff").path("applies").asBoolean()).isTrue();
    assertThat(view.path("signOff").path("qualification").asString())
        .isEqualTo("Sample qualified assessor");
    assertThat(detail.path("statement").asString())
        .contains("It is no certification", "invented samples");
    String at = "/api/v1/reports/" + report.path("reportId").asString() + "/content?format=";
    JsonNode file = ok(world.owner.browser().get(at + "json"));
    OpenApiSchemas.assertValid("ReportFile", file);
    assertThat(file.path("signOff").path("applies").asBoolean()).isTrue();
    assertThat(world.owner.browser().download(at + "pdf").statusCode()).isEqualTo(200);
    assertThat(world.owner.browser().download(at + "xlsx").statusCode()).isEqualTo(200);
    assertThat(code(sign(guest, report))).isEqualTo("REPORT_SIGNED_OFF");

    // The customer's own review comes on top and does not take the label away.
    String review =
        Json.read(
                world
                    .manager
                    .browser()
                    .post(
                        "/api/v1/reports/"
                            + report.path("reportId").asString()
                            + "/approval-requests",
                        "{}")
                    .body())
            .path("reviewId")
            .asString();
    ok(AssessmentWorld.decide(world.manager2, review, "approve"));
    JsonNode both = read(world.owner, report).path("report");
    assertThat(both.path("label").asString()).isEqualTo("qualified_assessor_reviewed");
    assertThat(both.path("approval").path("state").asString()).isEqualTo("approved");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'signOffReport'"
                    + " AND outcome = 'success' AND subject_id = ?",
                report.path("reportId").asString()))
        .isEqualTo(1);
  }

  @Test
  void changedResultsEndTheSignOff() {
    qualify(TODAY.plusDays(30));
    declare();
    JsonNode signed = made(world.manager);
    JsonNode unsigned = made(world.manager);
    created(sign(guest, signed));
    Fixtures.exec(
        "UPDATE psc.requirement_status SET row_version = row_version + 1, updated_at = now()"
            + " WHERE requirement_id = 'SDS-1.1' AND version_id = (SELECT id FROM"
            + " psc.assessment_version WHERE assessment_id = ?::uuid)",
        assessment);
    JsonNode view = read(world.owner, signed).path("report");
    assertThat(view.path("resultsChanged").asBoolean()).isTrue();
    assertThat(view.path("signOff").path("applies").asBoolean()).isFalse();
    assertThat(view.path("label").asString()).isEqualTo("qualified_assessor_reviewed");
    assertThat(code(sign(guest, unsigned))).isEqualTo("RESULTS_CHANGED");
  }

  @Test
  void aQualificationHasToStandOnThatDayForThisStandard() throws Exception {
    declare();
    JsonNode report = made(world.manager);
    PackContent second = PackFixtures.unique("sds-2", UUID.randomUUID().toString().substring(0, 8));
    world.operator.install(
        second.packId(), second.packVersion(), world.packs.stage(second), LinkedWorld.OPERATOR);
    OutsideAssessors.qualify(one, two, guest.userId(), second.packId(), TODAY.plusDays(5));
    assertThat(code(sign(guest, report))).isEqualTo("[NOT_QUALIFIED]");
    String id = qualify(TODAY.plusDays(5));
    JsonNode earlier = made(world.manager);
    created(sign(guest, earlier));
    // Withdrawn by one operator, at once.
    String body = "{\"reason\":\"No longer on the invented list.\"}";
    HttpResponse<String> withdrawn =
        Operators.stepUpPost(
            one,
            "/api/v1/admin/assessor-verifications/" + id + "/withdrawal",
            "adminWithdrawAssessorVerification",
            "assessor_qualification",
            id,
            body);
    assertThat(withdrawn.statusCode()).as(withdrawn.body()).isEqualTo(204);
    assertThat(code(sign(guest, report))).isEqualTo("[QUALIFICATION_ENDED]");
    // The earlier sign-off stays, with the date it had.
    JsonNode signOff = read(world.owner, earlier).path("report").path("signOff");
    assertThat(signOff.path("applies").asBoolean()).isTrue();
    assertThat(signOff.path("qualifiedUntil").asString()).isEqualTo(TODAY.plusDays(5).toString());
    // Ended by its date.
    qualify(TODAY.plusDays(1));
    Fixtures.exec("ALTER TABLE psc.assessor_qualification DISABLE TRIGGER qualification_change");
    Fixtures.exec(
        "UPDATE psc.assessor_qualification SET verified_until = ? WHERE user_id = ?"
            + " AND withdrawn_at IS NULL AND pack_id = ?",
        TODAY.minusDays(1),
        guest.userId(),
        world.packId);
    Fixtures.exec("ALTER TABLE psc.assessor_qualification ENABLE TRIGGER qualification_change");
    assertThat(missing()).containsExactly("QUALIFICATION_ENDED");
  }

  @Test
  void nobodySignsOffWithTheirOwnEvidenceOrOpenResults() throws Exception {
    qualify(TODAY.plusDays(5));
    declare();
    EvidenceFlow.readable(
        intake,
        world.actor("evidence_contributor"),
        world.tenant.id(),
        assessment,
        LinkedWorld.CLEANED,
        "SDS-1.1");
    nothingHandedIn();
    JsonNode report = made(world.manager);
    assertThat(missing()).isEmpty();
    // As if they had sent it in before they became the outside assessor.
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.evidence_upload SET uploaded_by = '"
              + guest.userId()
              + "' WHERE assessment_id = '"
              + assessment
              + "'");
    }
    assertThat(code(sign(guest, report))).isEqualTo("[OWN_EVIDENCE]");
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.requirement_status SET finding = 'undetermined' WHERE requirement_id ="
              + " 'SDS-1.1' AND version_id = (SELECT id FROM psc.assessment_version WHERE"
              + " assessment_id = '"
              + assessment
              + "')");
    }
    assertThat(missing()).containsExactly("OWN_EVIDENCE", "UNDECIDED_RESULTS");
    assertThat(sign(guest, report).statusCode()).isIn(409, 422);
  }

  /** What only the AI or Core set is not decided, until a person says the same. */
  @Test
  void aResultOnlyTheAiSetIsNotDecided() throws Exception {
    qualify(TODAY.plusDays(5));
    declare();
    assertThat(missing()).isEmpty();
    for (String source : List.of("ai", "core")) {
      try (var c = Fixtures.superuser();
          var s = c.createStatement()) {
        s.execute("SET session_replication_role = replica");
        s.execute(
            "UPDATE psc.requirement_status_history SET source = '"
                + source
                + "' WHERE dimension = 'finding' AND requirement_id = 'SDS-1.1' AND version_id ="
                + " (SELECT id FROM psc.assessment_version WHERE assessment_id = '"
                + assessment
                + "')");
      }
      assertThat(missing()).as(source).containsExactly("UNDECIDED_RESULTS");
      assertThat(standing(guest).path("undecided").asInt()).isEqualTo(1);
    }
    nothingHandedIn();
    assertThat(missing()).isEmpty();
    // Once is enough.
    assertThat(code(concluded("insufficient_evidence"))).isEqualTo("NO_CHANGE");
    // What a rule made of something else is not what the person said.
    JsonNode lowered = ok(concluded("satisfied"));
    assertThat(lowered.path("resultingValue").asString()).isEqualTo("insufficient_evidence");
    assertThat(missing()).containsExactly("UNDECIDED_RESULTS");
    nothingHandedIn();
    assertThat(missing()).isEmpty();
    // New evidence has to be looked at first.
    EvidenceFlow.readable(
        intake,
        world.actor("evidence_contributor"),
        world.tenant.id(),
        assessment,
        LinkedWorld.CLEANED,
        "SDS-1.1");
    assertThat(missing()).containsExactly("UNDECIDED_RESULTS");
    nothingHandedIn();
    assertThat(missing()).isEmpty();
  }

  /** Whoever made a report with a text of the AI does not lift its label alone (FR-REP-03). */
  @Test
  void nobodySignsOffTheirOwnDraftWithAiText() {
    String qualification = qualify(TODAY.plusDays(5));
    declare();
    Fixtures.asBefore(
        "INSERT INTO psc.status_proposal (id, tenant_id, version_id, requirement_id, dimension,"
            + " proposed_value, rationale, source, verdict, resulting_value, created_at)"
            + " SELECT gen_random_uuid(), s.tenant_id, s.version_id, s.requirement_id,"
            + " 'applicability', s.applicability, 'It stores data.', 'ai', 'allowed',"
            + " s.applicability, now() + interval '1 second' FROM psc.requirement_status s"
            + " JOIN psc.assessment_version v ON v.id = s.version_id"
            + " WHERE v.assessment_id = ?::uuid AND s.requirement_id = 'SDS-1.1'",
        assessment);
    JsonNode own = matrix(guest);
    assertThat(own.path("label").asString()).isEqualTo("ai_generated_draft");
    assertThat(own.path("maySignOff").asBoolean(true)).isFalse();
    assertThat(code(sign(guest, own))).isEqualTo("REPORT_OWN_DRAFT");
    UUID report = UUID.fromString(own.path("reportId").asString());
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                guest.userId(),
                "WITH s AS (INSERT INTO psc.assessor_sign_off (id, tenant_id, report_id,"
                    + " assessment_id, version_id, user_id, declaration_id, qualification_id,"
                    + " qualification, qualified_until, sample, results_fingerprint,"
                    + " content_sha256) SELECT gen_random_uuid(), r.tenant_id, r.id,"
                    + " r.assessment_id, r.version_id, ?, d.id, q.id, q.qualification,"
                    + " q.verified_until, q.sample, r.results_fingerprint, r.content_sha256"
                    + " FROM psc.report r JOIN psc.independence_declaration d"
                    + " ON d.version_id = r.version_id JOIN psc.assessor_qualification q"
                    + " ON q.id = ?::uuid WHERE r.id = ? RETURNING 1)"
                    + " SELECT count(*) FROM s",
                guest.userId(),
                qualification,
                report))
        .hasStackTraceContaining("psc:report_own_draft");
    // Somebody else's is another matter.
    JsonNode theirs = matrix(world.manager);
    assertThat(read(guest, theirs).path("report").path("maySignOff").asBoolean(false)).isTrue();
    created(sign(guest, theirs));
  }

  private JsonNode matrix(Actor by) {
    return read(by, created(report(by, assessment, "requirement_applicability_matrix")))
        .path("report");
  }

  /** What completion would refuse is not signed off either. */
  @Test
  void anAcceptedResultWithoutSufficientEvidenceTodayIsOutdated() throws Exception {
    qualify(TODAY.plusDays(5));
    declare();
    try (var c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.requirement_status SET critical = false, finding = 'satisfied', evidence_validation ="
              + " 'sufficient', accepted_at = now(), accepted_by = '"
              + world.assessor2.userId()
              + "' WHERE requirement_id = 'SDS-1.1' AND version_id = (SELECT id FROM"
              + " psc.assessment_version WHERE assessment_id = '"
              + assessment
              + "')");
    }
    assertThat(missing()).containsExactly("OUTDATED_RESULTS");
    assertThat(code(sign(guest, made(world.manager)))).isEqualTo("[OUTDATED_RESULTS]");
  }

  /** The same evidence from another account of the same person, also for the database. */
  @Test
  void anotherAccountOfThePersonCounts() throws Exception {
    String qualification = qualify(TODAY.plusDays(5));
    declare();
    Actor contributor = world.actor("evidence_contributor");
    EvidenceFlow.readable(
        intake, contributor, world.tenant.id(), assessment, LinkedWorld.CLEANED, "SDS-1.1");
    nothingHandedIn();
    JsonNode report = made(world.manager);
    Fixtures.exec(
        "UPDATE psc.app_user SET email = (SELECT upper(email) FROM psc.app_user WHERE id = ?)"
            + " WHERE id = ?",
        guest.userId(),
        contributor.userId());
    assertThat(code(sign(guest, report))).isEqualTo("[OWN_EVIDENCE]");
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                guest.userId(),
                "INSERT INTO psc.assessor_sign_off (id, tenant_id, report_id, assessment_id,"
                    + " version_id, user_id, declaration_id, qualification_id, qualification,"
                    + " qualified_until, sample, results_fingerprint, content_sha256) SELECT"
                    + " gen_random_uuid(), r.tenant_id, r.id, r.assessment_id, r.version_id, ?,"
                    + " d.id, q.id, q.qualification, q.verified_until, q.sample,"
                    + " r.results_fingerprint, r.content_sha256 FROM psc.report r JOIN"
                    + " psc.independence_declaration d ON d.version_id = r.version_id JOIN"
                    + " psc.assessor_qualification q ON q.id = ?::uuid WHERE r.id = ?",
                guest.userId(),
                qualification,
                UUID.fromString(report.path("reportId").asString())))
        .hasStackTraceContaining("psc:sign_off_own_evidence");
  }

  /** Two people, neither of them the assessor, and nothing in it that must not be stored. */
  @Test
  void operatorsAreTwoPeopleAndTypeNothingProhibited() {
    LocalDate until = TODAY.plusDays(5);
    String body = OutsideAssessors.qualification(guest.userId(), world.packId, until);
    String request =
        Json.read(OutsideAssessors.requestQualification(one, body).body())
            .path("reviewId")
            .asString();
    Operator twin =
        Operators.signInWithEmail(
            admin.port(),
            "twin-" + UUID.randomUUID(),
            one.email(),
            true,
            Operators.TENANT_OPERATORS);
    assertThat(code(Operators.decide(twin, request, "approve"))).isEqualTo("SOD_VIOLATION");
    Operator unknown =
        Operators.signInWithEmail(
            admin.port(),
            "unknown-" + UUID.randomUUID(),
            "unknown-" + UUID.randomUUID() + "@ops.example.test",
            false,
            Operators.TENANT_OPERATORS);
    assertThat(code(Operators.decide(unknown, request, "approve"))).isEqualTo("SOD_UNVERIFIABLE");

    Fixtures.exec(
        "UPDATE psc.app_user SET email = ? WHERE id = ?",
        two.email().toUpperCase(java.util.Locale.ROOT),
        guest.userId());
    assertThat(code(OutsideAssessors.requestQualification(two, body)))
        .contains("OWN_QUALIFICATION");
    assertThat(ok(Operators.decide(two, request, "approve")).path("status").asString())
        .isEqualTo("failed");

    assertThat(
            code(
                OutsideAssessors.requestQualification(
                    one, body.replace("for tests only", "card 4111 1111 1111 1111"))))
        .contains("PROHIBITED_CONTENT");
    assertThat(
            code(
                OutsideAssessors.requestQualification(
                    one, body.replace("Sample qualified assessor", "This company is certified"))))
        .contains("RESTRICTED_WORDING");
    assertThat(missing()).contains("NOT_QUALIFIED");
  }

  @Test
  void aStandardIsInventedOrRealAndOperatorsSeeWhatIsRecorded() {
    String id = qualify(TODAY.plusDays(5));
    String real =
        OutsideAssessors.qualification(guest.userId(), world.packId, TODAY.plusDays(9))
            .replace("\"sample\":true", "\"sample\":false");
    assertThat(code(OutsideAssessors.requestQualification(one, real))).contains("SAMPLE_MISMATCH");
    JsonNode list =
        ok(two.browser().get("/api/v1/admin/assessor-verifications?userId=" + guest.userId()));
    OpenApiSchemas.assertValidResponse("adminListAssessorVerifications", "200", list);
    assertThat(list.path("items").get(0).path("qualificationId").asString()).isEqualTo(id);
    assertThat(
            ok(two.browser().get("/api/v1/admin/assessor-verifications?packId=" + world.packId))
                .path("items")
                .size())
        .isEqualTo(1);
    assertThat(two.browser().get("/api/v1/admin/assessor-verifications").statusCode())
        .isEqualTo(400);
    // Withdrawing it does not make the standard real.
    HttpResponse<String> withdrawn =
        Operators.stepUpPost(
            one,
            "/api/v1/admin/assessor-verifications/" + id + "/withdrawal",
            "adminWithdrawAssessorVerification",
            "assessor_qualification",
            id,
            "{\"reason\":\"No longer on the invented list.\"}");
    assertThat(withdrawn.statusCode()).as(withdrawn.body()).isEqualTo(204);
    assertThat(code(OutsideAssessors.requestQualification(one, real))).contains("SAMPLE_MISMATCH");
    Operator pack = Operators.signIn(admin.port(), Operators.PACK_OPERATORS);
    assertThat(
            pack.browser()
                .get("/api/v1/admin/assessor-verifications?userId=" + guest.userId())
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  void onlyOutsideAssessorsSignAndTwoOperatorsQualify() {
    JsonNode report = made(world.manager);
    for (Actor other : List.of(world.manager, world.assessor, world.owner)) {
      assertThat(
              other
                  .browser()
                  .post("/api/v1/reports/" + report.path("reportId").asString() + "/sign-off", "{}")
                  .statusCode())
          .isEqualTo(403);
      assertThat(
              other
                  .browser()
                  .get("/api/v1/assessments/" + assessment + "/assessor-standing")
                  .statusCode())
          .isEqualTo(403);
    }
    String body = OutsideAssessors.qualification(guest.userId(), world.packId, TODAY.plusDays(5));
    HttpResponse<String> asked = OutsideAssessors.requestQualification(one, body);
    String request = Json.read(asked.body()).path("reviewId").asString();
    assertThat(code(Operators.decide(one, request, "approve"))).isEqualTo("SOD_VIOLATION");
    Operator pack = Operators.signIn(admin.port(), Operators.PACK_OPERATORS);
    assertThat(code(Operators.decide(pack, request, "approve"))).isEqualTo("FORBIDDEN");
    assertThat(pack.browser().post("/api/v1/admin/assessor-verifications", body).statusCode())
        .isEqualTo(403);
    assertThat(
            code(
                OutsideAssessors.requestQualification(
                    one,
                    OutsideAssessors.qualification(
                        UUID.randomUUID(), world.packId, TODAY.plusDays(5)))))
        .contains("UNKNOWN_SUBJECT");
    for (LocalDate end : List.of(TODAY.minusDays(1), TODAY.plusYears(4))) {
      assertThat(
              code(
                  OutsideAssessors.requestQualification(
                      one, OutsideAssessors.qualification(guest.userId(), world.packId, end))))
          .contains("INVALID_END");
    }
    assertThat(missing()).contains("NOT_QUALIFIED");
  }

  /** The database refuses what Core would have refused. */
  @Test
  void theDatabaseChecksTheSignOffItself() {
    JsonNode report = made(world.manager);
    String insert =
        "INSERT INTO psc.assessor_sign_off (id, tenant_id, report_id, assessment_id, version_id,"
            + " user_id, declaration_id, qualification_id, qualification, qualified_until, sample,"
            + " results_fingerprint, content_sha256) SELECT gen_random_uuid(), r.tenant_id, r.id,"
            + " r.assessment_id, r.version_id, ?, gen_random_uuid(), gen_random_uuid(), 'x',"
            + " current_date, true, r.results_fingerprint, r.content_sha256 FROM psc.report r"
            + " WHERE r.id = ?";
    UUID id = UUID.fromString(report.path("reportId").asString());
    assertThatThrownBy(() -> LinkedWorld.execAs(world.manager.userId(), insert, guest.userId(), id))
        .hasStackTraceContaining("psc:actor_mismatch");
    assertThatThrownBy(
            () -> LinkedWorld.execAs(world.manager.userId(), insert, world.manager.userId(), id))
        .hasStackTraceContaining("psc:sign_off_not_assessor");
    assertThatThrownBy(() -> LinkedWorld.execAs(guest.userId(), insert, guest.userId(), id))
        .hasStackTraceContaining("psc:sign_off_not_qualified");
    assertThatThrownBy(() ->
            LinkedWorld.execAs(
                guest.userId(),
                "UPDATE psc.report SET label = 'qualified_assessor_reviewed' WHERE id = ?",
                id))
        .hasStackTraceContaining("psc:report_invalid");
  }

  // ---------- Notes ----------

  @Test
  void notesReachTheOtherSideAndNothingElse() {
    String text = "Please show how old keys are removed.";
    created(note(guest, "SDS-1.1", "evidence_needed", text));
    assertThat(code(note(world.manager, "SDS-1.1", "observation", "No"))).isEqualTo("FORBIDDEN");
    created(note(world.manager, "SDS-1.1", "comment", "The file follows tomorrow."));
    assertThat(note(guest, "SDS-9.9", "comment", "Hm").statusCode()).isEqualTo(404);
    assertThat(code(note(guest, "SDS-1.1", "comment", "Card 4111 1111 1111 1111")))
        .isEqualTo("PROHIBITED_CONTENT");
    assertThat(note(guest, "SDS-1.1", "comment", "This company is PCI certified").statusCode())
        .isEqualTo(422);
    assertThat(note(world.owner, "SDS-1.1", "comment", "Hm").statusCode()).isEqualTo(403);
    String at = "/api/v1/assessments/" + assessment + "/assessor-notes";
    JsonNode page = ok(world.owner.browser().get(at + "?requirementId=SDS-1.1&limit=1"));
    OpenApiSchemas.assertValid("AssessorNotePage", page);
    assertThat(page.path("items").get(0).path("kind").asString()).isEqualTo("comment");
    JsonNode more =
        ok(guest.browser().get(at + "?limit=1&cursor=" + page.path("nextCursor").asString()));
    assertThat(more.path("items").get(0).path("text").asString()).isEqualTo(text);
    assertThat(more.path("items").get(0).path("mine").asBoolean()).isTrue();
    runs.events();
    assertThat(told(world.manager)).isEqualTo(1);
    assertThat(told(world.manager2)).isEqualTo(1);
    assertThat(told(guest)).isEqualTo(1);
    assertThat(told(world.owner)).isZero();
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    assertThat(elsewhere.browser().get(at).statusCode()).isEqualTo(404);
    assertThat(note(elsewhere, "SDS-1.1", "comment", "Hm").statusCode()).isEqualTo(404);
  }
}
