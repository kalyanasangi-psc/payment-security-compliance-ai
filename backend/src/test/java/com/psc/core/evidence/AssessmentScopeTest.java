package com.psc.core.evidence;

import static com.psc.core.evidence.LinkedWorld.LOG;
import static com.psc.core.evidence.LinkedWorld.decide;
import static com.psc.core.evidence.LinkedWorld.json;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.report;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.identityaccess.internal.Action;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.OutsideAssessors;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Somebody limited to single assessments (ADR-0009 amendment, V40) reaches these and nothing else:
 * not the neighbour of the same product, not the product. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class AssessmentScopeTest extends IntegrationTest {

  /** Released one by one after its check was looked at; the program has a list of its own. */
  private static final Set<String> RELEASED =
      Set.of(
          "listOrganizations",
          "listNotifications",
          "countUnreadNotifications",
          "markNotificationRead",
          "markAllNotificationsRead",
          "getNotificationPreferences",
          "updateNotificationPreferences",
          "listAssessments",
          "getAssessment",
          "getAssessmentVersion",
          "getCoverage",
          "getAssessmentProgress",
          "getRequirement",
          "listRequirementStatuses",
          "proposeRequirementStatus",
          "acceptRequirementConclusion",
          "listScopeDecisions",
          "listScopeCategories",
          "getAssessmentProfile",
          "listMyReviewTasks",
          "getReview",
          "assignReviewTask",
          "decideReview",
          "listEvidenceDefinitions",
          "listEvidenceRequests",
          "getEvidenceRecord",
          "listEvidenceVersions",
          "getEvidenceContent",
          "searchEvidence",
          "searchKnowledge",
          "listRequirementEvidence",
          "listCollectedAnswers",
          "getScanResults",
          "recordEvidenceFacts",
          "listLookAgain",
          "listSharedEvidence",
          "decideSharedEvidence",
          "listFindings",
          "listRemediations",
          "getRemediation",
          "generateReport",
          "listReports",
          "getReport",
          "getReportContent",
          "requestReportApproval",
          "listAiResults",
          "rejectAiSuggestion",
          "listCustomerFacts",
          "getAssessorStanding",
          "declareIndependence",
          "listAssessorNotes",
          "addAssessorNote",
          "listFieldwork",
          "recordFieldwork",
          "withdrawFieldwork",
          "signOffReport");

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private LinkedWorld w;
  private Actor guest;

  @BeforeEach
  void setUp() throws Exception {
    w = new LinkedWorld(port, artifacts).linked();
    guest = OutsideAssessors.guest(w.world, w.other);
  }

  private static HttpResponse<String> call(Browser browser, String method, String path) {
    return switch (method) {
      case "get" -> browser.get(path);
      case "delete" -> browser.delete(path);
      case "put" -> browser.put(path, "{}");
      case "patch" -> browser.patch(path, "{}", "\"1\"");
      default -> browser.post(path, "{}");
    };
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  /** Every call of the contract, aimed at the neighbouring assessment and at the product. */
  @Test
  void everyCallOfTheContractIsRefusedOrFindsNothing() {
    UUID evidence = w.evidence(intake);
    String report =
        created(report(w.world.manager, w.one, "scope_assessment")).path("reportId").asString();
    String review =
        Fixtures.text(
            "INSERT INTO psc.review_task (id, tenant_id, assessment_id, version_id, product_id,"
                + " kind, subject_type, subject_ref, status, due_at, expires_at) SELECT"
                + " gen_random_uuid(), v.tenant_id, v.assessment_id, v.id, a.product_id,"
                + " 'not_applicable_approval', 'requirement', 'SDS-1.2', 'open',"
                + " now() + interval '1 day', now() + interval '2 days'"
                + " FROM psc.assessment_version v JOIN psc.assessment a ON a.id = v.assessment_id"
                + " WHERE v.assessment_id = ?::uuid RETURNING id::text",
            w.one);
    Map<String, String> ids =
        Map.of(
            "assessmentId",
            w.one,
            "productId",
            w.world.productId,
            "environmentId",
            w.world.environmentId,
            "evidenceId",
            evidence.toString(),
            "reportId",
            report,
            "reviewId",
            review,
            "requirementId",
            "SDS-1.2",
            "linkedAssessmentId",
            w.other,
            "findingId",
            Fixtures.text(
                "SELECT id::text || ':SDS-1.2' FROM psc.assessment_version"
                    + " WHERE assessment_id = ?::uuid",
                w.one));
    Set<String> released = new TreeSet<>();
    List<String> problems = new ArrayList<>();
    for (var path : OpenApiSchemas.root().path("paths").properties()) {
      if (path.getKey().startsWith("/auth")) {
        continue; // signs the person out
      }
      for (var op : path.getValue().properties()) {
        JsonNode authz = op.getValue().path("x-authz");
        String id = op.getValue().path("operationId").asString();
        Action action = Action.byOperation(id).orElse(null);
        if (!"customer".equals(authz.path("listener").asString())
            || action == null
            || action.access() != Action.Access.ROLES) {
          continue;
        }
        String at = "/api/v1" + path.getKey();
        for (var e : ids.entrySet()) {
          at = at.replace("{" + e.getKey() + "}", e.getValue());
        }
        boolean aimed = !at.equals("/api/v1" + path.getKey()) && !at.contains("{");
        at = at.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
        if (id.equals("getReportContent")) {
          at += "?format=json";
        }
        HttpResponse<String> response = call(guest.browser(), op.getKey(), at);
        int status = response.statusCode();
        if (RELEASED.contains(id)) {
          released.add(id);
          if (aimed && status < 400) {
            problems.add(id + " answered " + status + " for the neighbour");
          } else if (aimed && op.getKey().equals("get") && status != 404 && status != 400) {
            problems.add(id + " answered " + status + " instead of 404");
          }
        } else if (status != 403 || !"FORBIDDEN".equals(code(response))) {
          problems.add(id + " is not released but answered " + status);
        }
      }
    }
    assertThat(problems).isEmpty();
    assertThat(released).containsExactlyInAnyOrderElementsOf(RELEASED);
    for (Action action : Action.values()) {
      if (action.access() == Action.Access.ROLES) {
        assertThat(action.forSingleAssessments())
            .as(action.operation())
            .isEqualTo(RELEASED.contains(action.operation()));
      }
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND outcome = 'denied'"
                    + " AND details ->> 'reason' = 'assessment_scope'",
                w.world.tenant.id()))
        .isPositive();
  }

  /** The security tests are not on their list, so the report about them is not either (TM-79). */
  @Test
  void theReportAboutTestsIsNotTheirs() {
    HttpResponse<String> made = report(guest, w.other, "security_test_requirement");
    assertThat(made.statusCode()).as(made.body()).isEqualTo(404);
    String tests =
        created(report(w.world.manager, w.other, "security_test_requirement"))
            .path("reportId")
            .asString();
    String scope = created(report(guest, w.other, "scope_assessment")).path("reportId").asString();
    assertThat(
            ok(guest.browser().get("/api/v1/assessments/" + w.other + "/reports"))
                .path("items")
                .findValuesAsString("reportId"))
        .contains(scope)
        .doesNotContain(tests);
    for (String path : List.of("", "/content?format=json")) {
      assertThat(guest.browser().get("/api/v1/reports/" + tests + path).statusCode())
          .isEqualTo(404);
    }
    assertThat(
            guest
                .browser()
                .post("/api/v1/reports/" + tests + "/approval-requests", "{}")
                .statusCode())
        .isEqualTo(404);
    // Nor do they learn of it from its review.
    HttpResponse<String> asked =
        w.world.manager.browser().post("/api/v1/reports/" + tests + "/approval-requests", "{}");
    assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
    String review = Json.read(asked.body()).path("reviewId").asString();
    ok(w.world.manager.browser().get("/api/v1/reviews/" + review));
    assertThat(guest.browser().get("/api/v1/reviews/" + review).statusCode()).isEqualTo(404);
    assertThat(ok(guest.browser().get("/api/v1/reviews")).path("items")).isEmpty();
  }

  @Test
  void listsHoldOnlyTheirOwnAssessment() {
    created(report(w.world.manager, w.one, "scope_assessment"));
    JsonNode list =
        ok(guest.browser().get("/api/v1/assessments?productId=" + w.world.productId)).path("items");
    assertThat(list.valueStream().map(a -> a.path("assessmentId").asString()))
        .containsExactly(w.other);
    ok(guest.browser().get("/api/v1/assessments/" + w.other));
    assertThat(ok(guest.browser().get("/api/v1/reviews")).path("items")).isEmpty();
    JsonNode mine = ok(guest.browser().get("/api/v1/me/memberships"));
    mine.forEach(m -> OpenApiSchemas.assertValid("Membership", m));
    assertThat(
            mine.valueStream()
                .filter(m -> m.path("active").asBoolean())
                .map(m -> m.path("singleAssessments").asBoolean()))
        .containsExactly(true);
    // The person who invites sees what the access is limited to.
    JsonNode person =
        ok(w.world.admin.browser().get("/api/v1/memberships"))
            .path("items")
            .valueStream()
            .filter(m -> m.path("userId").asString().equals(guest.userId().toString()))
            .findFirst()
            .orElseThrow();
    OpenApiSchemas.assertValid("TenantMember", person);
    assertThat(person.path("assessmentIds").get(0).asString()).isEqualTo(w.other);
  }

  @Test
  void sharedEvidenceShowsItsContentButNotWhereItComesFrom() {
    UUID evidence = w.evidence(intake);
    String content = "/api/v1/evidence/records/" + evidence + "/content";
    assertThat(guest.browser().get(content).statusCode()).isEqualTo(404);
    JsonNode offer = created(w.offer(w.world.manager, evidence, 1));
    HttpResponse<String> list =
        guest.browser().get("/api/v1/assessments/" + w.other + "/shared-evidence");
    JsonNode item = ok(list).path("items").get(0);
    assertThat(item.path("incoming").asBoolean()).isTrue();
    assertThat(item.path("sourcePackId").isNull()).isTrue();
    assertThat(list.body()).doesNotContain("Readiness").doesNotContain(w.one);
    assertThat(guest.browser().get(content).body()).contains("logs kept").doesNotContain(w.one);
    // They decide it for their standard and answer its questions.
    ok(decide(guest, offer, true, true, null));
    HttpResponse<String> answered =
        guest
            .browser()
            .post(
                "/api/v1/evidence/records/" + evidence + "/readings",
                json(
                    Map.of(
                        "evidenceVersion",
                        1,
                        "definitionId",
                        LOG,
                        "evidenceDate",
                        LocalDate.now(ZoneOffset.UTC).toString(),
                        "procedureTypes",
                        List.of("configuration_evidence"),
                        "answers",
                        Map.of("retention_days", 400),
                        "assessmentId",
                        w.other)));
    created(answered);
    // The record itself belongs to the other assessment.
    assertThat(guest.browser().get("/api/v1/assessments/" + w.one).statusCode()).isEqualTo(404);
    JsonNode still = ok(guest.browser().get(content));
    assertThat(still.toString()).doesNotContain(w.one).doesNotContain("SDS-1.2");
  }

  @Test
  void endedAccessIsNoAccess() {
    String at = "/api/v1/assessments/" + w.other;
    ok(guest.browser().get(at));
    Fixtures.revokeAll(guest.userId());
    assertThat(guest.browser().get(at).statusCode()).isIn(401, 403, 404);
  }

  @Test
  void onlyOutsideAssessorsAreLimitedToAssessments() {
    Map<String, Object> scope = Map.of("assessmentIds", List.of(w.one));
    String email = "x-" + UUID.randomUUID() + "@example.test";
    assertThat(code(OutsideAssessors.invite(w.world.admin, email, scope, "member", "org_admin")))
        .isEqualTo("ASSESSOR_ONLY");
    assertThat(
            code(
                OutsideAssessors.invite(
                    w.world.admin,
                    email,
                    scope,
                    "external_assessor",
                    "external_assessor",
                    "readonly_auditor")))
        .isEqualTo("ASSESSOR_ONLY");
    assertThat(
            code(
                OutsideAssessors.invite(
                    w.world.admin,
                    email,
                    Map.of("assessmentIds", List.of(UUID.randomUUID())),
                    "external_assessor",
                    "external_assessor")))
        .isEqualTo("UNKNOWN_ASSESSMENT");
    assertThat(
            code(
                OutsideAssessors.invite(
                    w.world.admin,
                    email,
                    Map.of(
                        "assessmentIds", List.of(w.one), "productIds", List.of(w.world.productId)),
                    "external_assessor",
                    "external_assessor")))
        .isEqualTo("ONE_KIND_OF_SCOPE");
    // An empty limit is a mistake and never the whole company.
    for (Map<String, Object> empty :
        List.<Map<String, Object>>of(
            Map.of(), Map.of("assessmentIds", List.of()), Map.of("productIds", List.of()))) {
      assertThat(
              code(
                  OutsideAssessors.invite(
                      w.world.admin, email, empty, "external_assessor", "external_assessor")))
          .isEqualTo("EMPTY_SCOPE");
    }
    HttpResponse<String> unnamed =
        OutsideAssessors.invite(
            w.world.admin,
            email,
            Map.of("assessmentIds", java.util.Collections.singletonList(null)),
            "external_assessor",
            "external_assessor");
    assertThat(unnamed.statusCode()).as(unnamed.body()).isEqualTo(400);
    // The database accepts no limit it could not read.
    for (String broken : List.of("[\"x\"]", "[1]", "[null]")) {
      assertThatThrownBy(() ->
              Fixtures.exec(
                  "UPDATE psc.membership SET scope = jsonb_build_object('type', 'assessments',"
                      + " 'assessmentIds', ?::jsonb) WHERE user_id = ?",
                  broken,
                  guest.userId()))
          .hasStackTraceContaining("membership_scope_check");
    }
  }
}
