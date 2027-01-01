package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static com.psc.core.support.AssessmentWorld.task;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Review queue (assignment, If-Match, SoD, expiry), pack migration through human approval (gate
 * 19), pack advisories (FR-PACK-10) and tenant isolation of every new endpoint.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class ReviewMigrationIsolationTest extends IntegrationTest {

  private static final String JUSTIFICATION =
      "The logging component is outside the documented boundary and holds no account data.";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-2");
  }

  private static int status(HttpResponse<String> response) {
    return response.statusCode();
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  /** An escalated N/A on SDS2-LG-1; returns the review id. */
  private String naReview(String assessmentId) {
    JsonNode verdict =
        ok(
            propose(
                world.manager,
                assessmentId,
                "SDS2-LG-1",
                "applicability",
                "not_applicable",
                JUSTIFICATION));
    return verdict.path("reviewId").asString();
  }

  @Test
  void queueAssignmentAndDecisionsEnforceEligibilityEtagsAndSod() {
    String id = world.createAssessment(world.manager);
    String review = naReview(id);
    Actor a = world.assessor;

    JsonNode queue = ok(a.browser().get("/api/v1/reviews"));
    OpenApiSchemas.assertValidResponse("listMyReviewTasks", "200", queue);
    JsonNode t = task(a, review);
    assertThat(t).isNotNull();
    assertThat(t.path("kind").asString()).isEqualTo("not_applicable_approval");
    assertThat(t.path("status").asString()).isEqualTo("open");
    assertThat(t.path("overdue").asBoolean()).isFalse();
    assertThat(task(world.owner, review)).as("product owner may not decide N/A").isNull();
    assertThat(task(world.manager, review)).as("requester").isNull();

    // Self-assignment; a non-admin may not assign someone else; stale ETag is 412.
    String assign = "/api/v1/reviews/" + review + "/assignment";
    String toA2 = "{\"assigneeUserId\":\"" + world.assessor2.userId() + "\"}";
    assertThat(code(a.browser().post(assign, toA2, Map.of("If-Match", t.path("etag").asString()))))
        .isEqualTo("NOT_ELIGIBLE");
    String self = "{\"assigneeUserId\":\"" + a.userId() + "\"}";
    HttpResponse<String> assigned =
        a.browser().post(assign, self, Map.of("If-Match", t.path("etag").asString()));
    assertThat(status(assigned)).as(assigned.body()).isEqualTo(200);
    OpenApiSchemas.assertValid("ReviewTask", Json.read(assigned.body()));
    assertThat(
            status(a.browser().post(assign, self, Map.of("If-Match", t.path("etag").asString()))))
        .isEqualTo(412);
    // The requester cannot be assigned (SoD), even by an administrator.
    JsonNode current = task(a, review);
    String toRequester = "{\"assigneeUserId\":\"" + world.manager.userId() + "\"}";
    assertThat(
            code(
                world
                    .admin
                    .browser()
                    .post(
                        assign, toRequester, Map.of("If-Match", current.path("etag").asString()))))
        .isEqualTo("SOD_VIOLATION");

    // Another eligible reviewer cannot decide a task assigned to someone else.
    HttpResponse<String> other = decide(world.assessor2, review, "approve");
    assertThat(status(other)).isIn(409, 412);

    // Decision without step-up is refused; with step-up it is applied.
    HttpResponse<String> noStepUp =
        a.browser()
            .post(
                "/api/v1/reviews/" + review + "/decision",
                "{\"decision\":\"approve\"}",
                Map.of("If-Match", task(a, review).path("etag").asString()));
    assertThat(status(noStepUp)).isEqualTo(403);
    HttpResponse<String> approved = decide(a, review, "approve");
    assertThat(status(approved)).as(approved.body()).isEqualTo(200);
    OpenApiSchemas.assertValidResponse("decideReview", "200", Json.read(approved.body()));
    assertThat(requirement(a, id, "SDS2-LG-1").path("applicability").asString())
        .isEqualTo("not_applicable");
    // A decided review never changes (FR-REV-03c).
    assertThat(status(decide(a, review, "reject"))).isIn(409, 412);
  }

  @Test
  void rejectedNotApplicableRestoresThePreviousValueAndRequestChangesRequeues() {
    String id = world.createAssessment(world.manager);
    String review = naReview(id);
    Actor a = world.assessor;
    assertThat(status(decide(a, review, "request_changes"))).isEqualTo(200);
    JsonNode t = task(a, review);
    assertThat(t.path("status").asString()).isEqualTo("open");
    assertThat(status(decide(a, review, "reject"))).isEqualTo(200);
    JsonNode req = requirement(a, id, "SDS2-LG-1");
    assertThat(req.path("applicability").asString()).isEqualTo("undetermined");
    assertThat(req.path("approval").asString()).isEqualTo("rejected");
  }

  @Test
  void expiredAssignmentsReturnToTheQueueAndOverdueTasksAreFlagged() {
    String id = world.createAssessment(world.manager);
    String review = naReview(id);
    Actor a = world.assessor;
    JsonNode t = task(a, review);
    a.browser()
        .post(
            "/api/v1/reviews/" + review + "/assignment",
            "{\"assigneeUserId\":\"" + a.userId() + "\"}",
            Map.of("If-Match", t.path("etag").asString()));
    assertThatThrownBy(() ->
            Fixtures.exec(
                "SELECT set_config('app.user_id', ?, false); UPDATE psc.review_task SET status ="
                    + " 'decided', decision = 'approve', decided_by = ?::uuid, decided_at = now()"
                    + " WHERE id = ?::uuid",
                world.assessor2.userId().toString(),
                world.assessor2.userId().toString(),
                review))
        .hasStackTraceContaining("psc:review_assigned_to_other");
    Fixtures.exec(
        "UPDATE psc.review_task SET expires_at = now() - interval '1 minute',"
            + " due_at = now() - interval '1 minute' WHERE id = ?::uuid",
        review);
    // Even before the task is back in the queue, nobody decides it on an assignment that ran out.
    HttpResponse<String> late = decide(a, review, "approve");
    assertThat(status(late)).isEqualTo(409);
    assertThat(late.body()).contains("REVIEW_ASSIGNMENT_EXPIRED");
    assertThatThrownBy(() ->
            Fixtures.exec(
                "SELECT set_config('app.user_id', ?, false); UPDATE psc.review_task SET status ="
                    + " 'decided', decision = 'approve', decided_by = assignee_id, decided_at ="
                    + " now() WHERE id = ?::uuid",
                a.userId().toString(),
                review))
        .hasStackTraceContaining("psc:review_assignment_expired");
    assertThat(Fixtures.count("SELECT psc.requeue_expired_review_tasks(100)")).isPositive();
    JsonNode requeued = task(world.assessor2, review);
    assertThat(requeued).isNotNull();
    assertThat(requeued.path("status").asString()).isEqualTo("open");
    assertThat(requeued.path("assigneeUserId").isNull()).isTrue();
    assertThat(requeued.path("overdue").asBoolean()).isTrue();
  }

  // Release gate 19 (pack version migration) evidence.

  @ReleaseGate(19)
  @Test
  void approvedMigrationCreatesANewVersionAndLeavesThePriorVersionUnchanged() throws Exception {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    ok(propose(m, id, "SDS2-AC-1", "applicability", "applicable", "Privileged accounts exist"));
    JsonNode before = ok(m.browser().get("/api/v1/assessments/" + id + "/versions/1"));
    OpenApiSchemas.assertValidResponse("getAssessmentVersion", "200", before);

    // Install 1.3.0 of the same pack (the operator supersedes 1.2.0).
    PackContent v2 = PackFixtures.withVersion(world.pack, "1.3.0");
    world.operator.install(
        v2.packId(), "1.3.0", world.packs.stage(v2), "email:ops.alice@ops.example.test");
    // Publishing a new pack version never changes an existing assessment (FR-ASM-02).
    assertThat(
            ok(m.browser().get("/api/v1/assessments/" + id))
                .path("packs")
                .get(0)
                .path("packVersion")
                .asString())
        .isEqualTo("1.2.0");

    String body =
        "{\"reason\":\"Adopt the corrected pack\",\"migrateTo\":[{\"packId\":\""
            + world.packId
            + "\",\"packVersion\":\"1.3.0\"}]}";
    HttpResponse<String> requested =
        m.browser().post("/api/v1/assessments/" + id + "/versions", body);
    assertThat(status(requested)).as(requested.body()).isEqualTo(202);
    String review = Json.read(requested.body()).path("reviewId").asString();
    assertThat(status(m.browser().post("/api/v1/assessments/" + id + "/versions", body)))
        .isEqualTo(409);
    // Assessors and the requester cannot approve migrations; another manager can.
    assertThat(task(world.assessor, review)).isNull();
    assertThat(task(m, review)).isNull();
    HttpResponse<String> approved = decide(world.manager2, review, "approve");
    assertThat(status(approved)).as(approved.body()).isEqualTo(200);

    JsonNode summary = ok(m.browser().get("/api/v1/assessments/" + id));
    assertThat(summary.path("currentVersionNo").asInt()).isEqualTo(2);
    assertThat(summary.path("packs").get(0).path("packVersion").asString()).isEqualTo("1.3.0");
    assertThat(requirement(m, id, "SDS2-AC-1").path("applicability").asString())
        .as("statuses are re-enumerated, never carried over silently")
        .isEqualTo("undetermined");
    JsonNode after = ok(m.browser().get("/api/v1/assessments/" + id + "/versions/1"));
    assertThat(after).as("prior version unchanged (gate 19)").isEqualTo(before);
    JsonNode v2view = ok(m.browser().get("/api/v1/assessments/" + id + "/versions/2"));
    OpenApiSchemas.assertValidResponse("getAssessmentVersion", "200", v2view);
    assertThat(v2view.path("supersedesVersionNo").asInt()).isEqualTo(1);
    assertThat(
            Fixtures.text(
                "SELECT closed_reason FROM psc.assessment_version WHERE assessment_id = ?::uuid"
                    + " AND version_no = 1",
                id))
        .isEqualTo("superseded");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status_history h JOIN psc.assessment_version v"
                    + " ON v.id = h.version_id WHERE v.assessment_id = ?::uuid AND v.version_no = 1",
                id))
        .as("history of the prior version kept")
        .isEqualTo(1);
  }

  @Test
  void advisoriesFlagAssessmentsRaiseReviewsAndBlockNewPins() throws Exception {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    world.operator.raiseAdvisory(
        world.packId,
        "1.2.0",
        "high",
        "Synthetic defect in a sufficiency rule",
        List.of(),
        "email:ops.alice@ops.example.test");
    JsonNode summary = ok(m.browser().get("/api/v1/assessments/" + id));
    assertThat(summary.path("packs").get(0).path("advisory").asBoolean()).isTrue();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.review_task WHERE assessment_id = ?::uuid"
                    + " AND kind = 'pack_advisory_review' AND status = 'open'",
                id))
        .isEqualTo(1);
    HttpResponse<String> blocked =
        m.browser()
            .post(
                "/api/v1/assessments",
                "{\"environmentId\":\""
                    + world.environmentId
                    + "\",\"packIds\":[\""
                    + world.packId
                    + "\"],\"name\":\"Another\"}");
    assertThat(status(blocked)).isEqualTo(409);
    assertThat(code(blocked)).isEqualTo("NO_PUBLISHED_PACK_VERSION");
  }

  @Test
  void anotherTenantGets404OnEveryAssessmentAndReviewEndpoint() {
    String id = world.createAssessment(world.manager);
    String review = naReview(id);
    Fixtures.Tenant other = Fixtures.tenant("iso" + id.substring(0, 6));
    Browser outsider =
        Users.signIn(port, other, "compliance_manager", "internal_assessor").browser();
    String base = "/api/v1/assessments/" + id;
    for (String path :
        List.of(
            base,
            base + "/versions/1",
            base + "/coverage",
            base + "/requirements",
            base + "/scope-decisions")) {
      assertThat(status(outsider.get(path))).as(path).isEqualTo(404);
    }
    assertThat(ok(outsider.get("/api/v1/assessments")).path("items")).isEmpty();
    assertThat(ok(outsider.get("/api/v1/reviews")).path("items")).isEmpty();
    Map<String, String> etag = Map.of("If-Match", "\"av-1\"");
    assertThat(
            status(outsider.post(base + "/lifecycle-transitions", "{\"to\":\"discovery\"}", etag)))
        .isEqualTo(404);
    assertThat(
            status(
                outsider.post(
                    base + "/requirements/SDS2-AC-1/proposals",
                    "{\"dimension\":\"applicability\",\"proposedValue\":\"applicable\","
                        + "\"rationale\":\"x\"}",
                    Map.of("If-Match", "\"rs-1\""))))
        .isEqualTo(404);
    assertThat(
            status(
                outsider.post(
                    "/api/v1/reviews/" + review + "/assignment",
                    "{\"assigneeUserId\":\"" + world.assessor.userId() + "\"}",
                    Map.of("If-Match", "\"rt-1\""))))
        .isEqualTo(404);
    assertThat(status(outsider.post(base + "/versions", "{\"reason\":\"x\"}"))).isEqualTo(404);
    // Creating an assessment on another tenant's environment is 404 too.
    assertThat(
            status(
                outsider.post(
                    "/api/v1/assessments",
                    "{\"environmentId\":\""
                        + world.environmentId
                        + "\",\"packIds\":[\""
                        + world.packId
                        + "\"],\"name\":\"X\"}")))
        .isEqualTo(404);
  }

  @Test
  void productScopedMembersSeeOnlyTheirProducts() {
    String id = world.createAssessment(world.manager);
    String review = naReview(id);
    Users.SignedIn scoped = Users.signIn(port, world.tenant, "internal_assessor");
    String otherProduct =
        Json.read(
                world
                    .admin
                    .browser()
                    .post(
                        "/api/v1/organizations/"
                            + Fixtures.text(
                                "SELECT organization_id::text FROM psc.product WHERE id = ?::uuid",
                                world.productId)
                            + "/products",
                        "{\"name\":\"Other\"}")
                    .body())
            .path("productId")
            .asString();
    Fixtures.scopeToProducts(Fixtures.userId(world.tenant, scoped.subject()), otherProduct);
    Browser browser = scoped.browser();
    assertThat(status(browser.get("/api/v1/assessments/" + id))).isEqualTo(404);
    assertThat(ok(browser.get("/api/v1/assessments")).path("items")).isEmpty();
    assertThat(ok(browser.get("/api/v1/reviews")).toString()).doesNotContain(review);
  }

  @Test
  void onePackPerAssessmentAndEntitlementIsRequired() {
    Actor m = world.manager;
    HttpResponse<String> two =
        m.browser()
            .post(
                "/api/v1/assessments",
                "{\"environmentId\":\""
                    + world.environmentId
                    + "\",\"packIds\":[\""
                    + world.packId
                    + "\",\"other\"],\"name\":\"Two\"}");
    assertThat(code(two)).isEqualTo("ONE_PACK_PER_ASSESSMENT");
    HttpResponse<String> notEntitled =
        m.browser()
            .post(
                "/api/v1/assessments",
                "{\"environmentId\":\""
                    + world.environmentId
                    + "\",\"packIds\":[\"not-entitled\"],\"name\":\"N\"}");
    assertThat(status(notEntitled)).isEqualTo(403);
    assertThat(code(notEntitled)).isEqualTo("PACK_NOT_ENTITLED");
  }
}
