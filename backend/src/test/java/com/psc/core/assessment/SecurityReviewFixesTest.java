package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static com.psc.core.support.AssessmentWorld.scope;
import static com.psc.core.support.AssessmentWorld.task;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.PackFixtures;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Regression tests for the increment 1.3 security review findings (SDS-2 world). */
class SecurityReviewFixesTest extends IntegrationTest {

  private static final String JUSTIFICATION =
      "The component handles marketing content only and is outside the documented boundary.";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-2");
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  private String versionId(String assessmentId) {
    return Fixtures.text(
        "SELECT v.id::text FROM psc.assessment_version v JOIN psc.assessment a ON a.id ="
            + " v.assessment_id AND v.version_no = a.current_version_no WHERE a.id = ?::uuid",
        assessmentId);
  }

  @Test
  void m1ChangingTheBasisOfASatisfiedFindingReopensItInsteadOfFailing() {
    String id = world.createAssessment(world.manager);
    // Synthetic Satisfied state (unreachable through the API in Phase 1).
    Fixtures.exec(
        "UPDATE psc.requirement_status SET applicability = 'applicable',"
            + " evidence_validation = 'sufficient', finding = 'satisfied'"
            + " WHERE version_id = ?::uuid AND requirement_id = 'SDS2-LG-1'",
        versionId(id));
    HttpResponse<String> outdated =
        propose(world.manager, id, "SDS2-LG-1", "evidenceValidation", "outdated", "Review aged");
    assertThat(outdated.statusCode()).as(outdated.body()).isEqualTo(200);
    JsonNode req = requirement(world.manager, id, "SDS2-LG-1");
    assertThat(req.path("evidenceValidation").asString()).isEqualTo("outdated");
    assertThat(req.path("finding").asString()).isEqualTo("assessment_in_progress");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status_history WHERE version_id = ?::uuid"
                    + " AND reasons::text LIKE '%DEPENDENT_FINDING_REOPENED%'",
                versionId(id)))
        .isEqualTo(1);
  }

  @Test
  void m1EscalatingNotApplicableOnASatisfiedRequirementReopensTheFindingFirst() {
    String id = world.createAssessment(world.manager);
    Fixtures.exec(
        "UPDATE psc.requirement_status SET applicability = 'applicable',"
            + " evidence_validation = 'sufficient', finding = 'satisfied'"
            + " WHERE version_id = ?::uuid AND requirement_id = 'SDS2-LG-1'",
        versionId(id));
    JsonNode na =
        ok(
            propose(
                world.manager, id, "SDS2-LG-1", "applicability", "not_applicable", JUSTIFICATION));
    assertThat(na.path("verdict").asString()).isEqualTo("escalated");
    JsonNode req = requirement(world.manager, id, "SDS2-LG-1");
    assertThat(req.path("applicability").asString()).isEqualTo("not_applicable_pending_approval");
    assertThat(req.path("finding").asString()).isEqualTo("assessment_in_progress");
  }

  @Test
  void n4AnotherEscalationReplacesTheLiveTask() {
    String id = world.createAssessment(world.manager);
    String first =
        ok(propose(world.manager, id, "SDS2-LG-1", "remediation", "closed", "Fixed"))
            .path("reviewId")
            .asString();
    ok(propose(world.manager, id, "SDS2-LG-1", "remediation", "open", "Retest failed"));
    String second =
        ok(propose(world.owner, id, "SDS2-LG-1", "remediation", "closed", "Fixed again"))
            .path("reviewId")
            .asString();
    assertThat(second).isNotEqualTo(first);
    assertThat(Fixtures.text("SELECT status FROM psc.review_task WHERE id = ?::uuid", first))
        .isEqualTo("cancelled");
    assertThat(Fixtures.text("SELECT status FROM psc.review_task WHERE id = ?::uuid", second))
        .isEqualTo("open");
  }

  /** The owner's lock-only policy never lets it update another tenant's version (re-review). */
  @Test
  void theOwnerLockPolicyGrantsNoCrossTenantUpdate() throws Exception {
    world.createAssessment(world.manager);
    try (Connection c = Fixtures.asOwner()) {
      c.setAutoCommit(false);
      for (String tenant : new String[] {java.util.UUID.randomUUID().toString(), ""}) {
        try (Statement s = c.createStatement()) {
          s.execute("SELECT set_config('app.tenant_id', '" + tenant + "', true)");
          s.execute("SAVEPOINT a");
          assertThatThrownBy(() ->
                  s.executeUpdate(
                      // Open versions only: a closed one is refused first by the
                      // immutability trigger, which would hide the policy under test.
                      "UPDATE psc.assessment_version SET row_version = row_version"
                          + " WHERE immutable_at IS NULL"))
              .isInstanceOf(SQLException.class)
              .hasMessageContaining("row-level security");
          s.execute("ROLLBACK TO SAVEPOINT a");
        }
      }
      c.rollback();
    }
  }

  @Test
  void m2ANewerProposalCancelsTheStaleEscalation() {
    String id = world.createAssessment(world.manager);
    JsonNode closure =
        ok(propose(world.manager, id, "SDS2-LG-1", "remediation", "closed", "Fixed and retested"));
    assertThat(closure.path("resultingValue").asString()).isEqualTo("closure_submitted");
    String review = closure.path("reviewId").asString();
    ok(propose(world.manager, id, "SDS2-LG-1", "remediation", "in_progress", "Retest failed"));
    assertThat(Fixtures.text("SELECT status FROM psc.review_task WHERE id = ?::uuid", review))
        .isEqualTo("cancelled");
    assertThat(decide(world.assessor, review, "approve").statusCode()).isIn(409, 412);
    assertThat(requirement(world.manager, id, "SDS2-LG-1").path("remediation").asString())
        .isEqualTo("in_progress");
  }

  @Test
  void m3AndL9AdvisoryTasksAreAuditedAnnouncedAndNeverRecreated() throws Exception {
    String id = world.createAssessment(world.manager);
    world.operator.raiseAdvisory(
        world.packId,
        "1.0.0",
        "medium",
        "Synthetic advisory",
        List.of(),
        "email:ops.alice@ops.example.test");
    String task =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'pack_advisory_review'",
            id);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'raiseReviewTask'"
                    + " AND subject_id = ?",
                task))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE event_type = 'review.created'"
                    + " AND subject_id = ?",
                task))
        .isEqualTo(1);
    String advisory =
        Fixtures.text("SELECT subject_ref FROM psc.review_task WHERE id = ?::uuid", task);
    Fixtures.exec("UPDATE psc.review_task SET status = 'cancelled' WHERE id = ?::uuid", task);
    assertThat(Fixtures.count("SELECT psc.create_advisory_review_tasks(?::uuid)", advisory))
        .isZero();
  }

  @Test
  void l1AnEtagOfAnotherVersionNeverMatches() throws Exception {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    String v1Etag = AssessmentWorld.etag(m, id);
    String v1ReqEtag = requirement(m, id, "SDS2-AC-1").path("etag").asString();
    PackContent v2 = PackFixtures.withVersion(world.pack, "1.1.0");
    world.operator.install(
        v2.packId(), "1.1.0", world.packs.stage(v2), "email:ops.alice@ops.example.test");
    HttpResponse<String> requested =
        m.browser()
            .post(
                "/api/v1/assessments/" + id + "/versions",
                "{\"reason\":\"Migrate\",\"migrateTo\":[{\"packId\":\""
                    + world.packId
                    + "\",\"packVersion\":\"1.1.0\"}]}");
    String review = Json.read(requested.body()).path("reviewId").asString();
    assertThat(decide(world.manager2, review, "approve").statusCode()).isEqualTo(200);
    assertThat(AssessmentWorld.etag(m, id)).isNotEqualTo(v1Etag);
    HttpResponse<String> stale =
        m.browser()
            .post(
                "/api/v1/assessments/" + id + "/lifecycle-transitions",
                "{\"to\":\"discovery\"}",
                Map.of("If-Match", v1Etag));
    assertThat(stale.statusCode()).isEqualTo(412);
    HttpResponse<String> staleReq =
        m.browser()
            .post(
                "/api/v1/assessments/" + id + "/requirements/SDS2-AC-1/proposals",
                "{\"dimension\":\"applicability\",\"proposedValue\":\"applicable\","
                    + "\"rationale\":\"x\"}",
                Map.of("If-Match", v1ReqEtag));
    assertThat(staleReq.statusCode()).isEqualTo(412);
  }

  @Test
  void l4OnlyAnAdministratorTakesOverAnAssignedTask() {
    String id = world.createAssessment(world.manager);
    String review =
        ok(propose(
                world.manager, id, "SDS2-LG-1", "applicability", "not_applicable", JUSTIFICATION))
            .path("reviewId")
            .asString();
    String path = "/api/v1/reviews/" + review + "/assignment";
    JsonNode t = task(world.assessor, review);
    assertThat(
            world
                .assessor
                .browser()
                .post(
                    path,
                    "{\"assigneeUserId\":\"" + world.assessor.userId() + "\"}",
                    Map.of("If-Match", t.path("etag").asString()))
                .statusCode())
        .isEqualTo(200);
    String etag =
        Json.read(world.assessor.browser().get("/api/v1/reviews").body())
            .path("items")
            .valueStream()
            .filter(i -> i.path("reviewId").asString().equals(review))
            .findFirst()
            .orElseThrow()
            .path("etag")
            .asString();
    HttpResponse<String> takeover =
        world
            .assessor2
            .browser()
            .post(
                path,
                "{\"assigneeUserId\":\"" + world.assessor2.userId() + "\"}",
                Map.of("If-Match", etag));
    assertThat(code(takeover)).isEqualTo("NOT_ELIGIBLE");
    HttpResponse<String> reassigned =
        world
            .admin
            .browser()
            .post(
                path,
                "{\"assigneeUserId\":\"" + world.assessor2.userId() + "\"}",
                Map.of("If-Match", etag));
    assertThat(reassigned.statusCode()).as(reassigned.body()).isEqualTo(200);
  }

  @Test
  void l5AnApprovedExclusionIsNotSupersededInTheSameVersion() {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    move(m, id, "discovery", "profile_confirmation");
    decide(
        world.owner,
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation'",
            id),
        "approve");
    move(m, id, "scoping");
    JsonNode out = AssessmentWorld.created(scope(m, id, "marketing", "out", JUSTIFICATION));
    assertThat(decide(world.assessor, out.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);
    HttpResponse<String> again = scope(m, id, "marketing", "in", "Now stores data");
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(code(again)).isEqualTo("SCOPE_DECISION_GRANTED");
  }

  @Test
  void l8TheAcceptanceFunctionChecksActorAndConclusion() throws Exception {
    String id = world.createAssessment(world.manager);
    String version = versionId(id);
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute(
            "SELECT set_config('app.tenant_id', '"
                + world.tenant.id()
                + "', true),"
                + " set_config('app.user_id', '"
                + world.assessor.userId()
                + "', true)");
      }
      String call =
          "SELECT psc.record_requirement_acceptance('"
              + version
              + "', 'SDS2-LG-1', 1, '%s',"
              + " true, '[]')";
      for (Object[] probe :
          new Object[][] {
            {world.assessor2.userId(), "psc:actor_mismatch"},
            {world.assessor.userId(), "psc:not_concluded"}
          }) {
        assertThatThrownBy(
                () -> {
                  try (Statement s = c.createStatement()) {
                    s.execute("SAVEPOINT p");
                    try {
                      s.executeQuery(String.format(call, probe[0]));
                    } finally {
                      s.execute("ROLLBACK TO SAVEPOINT p");
                    }
                  }
                })
            .isInstanceOf(SQLException.class)
            .hasMessageContaining((String) probe[1]);
      }
      c.rollback();
    }
  }

  @Test
  void l10AndL11EntitlementIsRecheckedAndNamesAreScreened() throws Exception {
    Actor m = world.manager;
    HttpResponse<String> claim =
        m.browser()
            .post(
                "/api/v1/assessments",
                "{\"environmentId\":\""
                    + world.environmentId
                    + "\",\"packIds\":[\""
                    + world.packId
                    + "\"],\"name\":\"Certified readiness\"}");
    assertThat(claim.statusCode()).isEqualTo(422);
    assertThat(code(claim)).isEqualTo("GUARDRAIL_G13_RESTRICTED_VOCABULARY");
    String id = world.createAssessment(m);
    world.operator.revoke(world.tenant.id(), world.packId, "email:ops.alice@ops.example.test");
    HttpResponse<String> requested =
        m.browser().post("/api/v1/assessments/" + id + "/versions", "{\"reason\":\"Reassess\"}");
    assertThat(requested.statusCode()).isEqualTo(403);
    assertThat(code(requested)).isEqualTo("PACK_NOT_ENTITLED");
  }
}
