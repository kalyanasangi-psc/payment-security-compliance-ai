package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.complete;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static com.psc.core.support.AssessmentWorld.scope;
import static com.psc.core.support.AssessmentWorld.transition;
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

/**
 * End-to-end synthetic assessment on SDS-1: guarded lifecycle, scope decisions (G9), applicability
 * with N/A approval (G7), Phase 1 fail-closed findings (G2/G5), SoD (G15), completion (G12) and
 * immutability of the completed version (gate 20).
 */
class AssessmentLifecycleTest extends IntegrationTest {

  private static final String JUSTIFICATION =
      "The component handles marketing content only and is outside the documented boundary.";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
  }

  private static JsonNode problem(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValid("Problem", body);
    return body;
  }

  private static List<String> violationCodes(JsonNode problem) {
    return problem.path("violations").valueStream().map(v -> v.path("code").asString()).toList();
  }

  /** Drives an assessment from created to applicability with an approved exclusion. */
  private String toApplicability() {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    move(m, id, "discovery", "profile_confirmation");
    JsonNode refused = problem(transition(m, id, "scoping"), 422);
    assertThat(violationCodes(refused)).contains("LIFECYCLE_PROFILE_NOT_DECIDED");
    String profileTask =
        AssessmentWorld.task(world.owner, profileReview(id)).path("reviewId").asString();
    assertThat(decide(world.owner, profileTask, "approve").statusCode()).isEqualTo(200);
    move(m, id, "scoping");
    JsonNode exclusion =
        AssessmentWorld.created(scope(m, id, "marketing-site", "out", JUSTIFICATION));
    OpenApiSchemas.assertValid("ScopeDecision", exclusion);
    assertThat(exclusion.path("approvalState").asString()).isEqualTo("pending");
    move(m, id, "scope_review");
    assertThat(violationCodes(problem(transition(m, id, "applicability"), 422)))
        .contains("LIFECYCLE_SCOPE_NOT_APPROVED");
    assertThat(
            decide(world.assessor, exclusion.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);
    AssessmentWorld.created(scope(m, id, AssessmentWorld.COMPONENT, "in", "It stores the data"));
    move(m, id, "applicability");
    return id;
  }

  private String profileReview(String assessmentId) {
    return Fixtures.text(
        "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
            + " AND kind = 'profile_confirmation' AND status = 'open'",
        assessmentId);
  }

  // Release gate 20 (historical assessment preservation) evidence.

  @ReleaseGate(20)
  @Test
  void syntheticAssessmentRunsToCompletionAndBecomesImmutable() throws Exception {
    Actor m = world.manager;
    String id = toApplicability();

    // Enumeration equals the pinned catalogue's assessable requirements, all initial.
    JsonNode list = ok(m.browser().get("/api/v1/assessments/" + id + "/requirements"));
    OpenApiSchemas.assertValidResponse("listRequirementStatuses", "200", list);
    assertThat(list.path("items").valueStream().map(i -> i.path("requirementId").asString()))
        .containsExactly("SDS-1.1", "SDS-1.2");
    assertThat(list.path("items").get(0).path("finding").asString()).isEqualTo("not_assessed");
    assertThat(list.path("items").get(0).path("testing").asString()).isEqualTo("not_required");

    // Applicability must be resolved before planning.
    assertThat(violationCodes(problem(transition(m, id, "planning"), 422)))
        .contains("LIFECYCLE_APPLICABILITY_UNDETERMINED");
    JsonNode applicable =
        ok(propose(m, id, "SDS-1.1", "applicability", "applicable", "Component stores the data"));
    OpenApiSchemas.assertValid("TransitionVerdict", applicable);
    assertThat(applicable.path("verdict").asString()).isEqualTo("allowed");

    // G7: N/A escalates to pending approval with a review task; the proposer cannot decide it.
    JsonNode na = ok(propose(m, id, "SDS-1.2", "applicability", "not_applicable", JUSTIFICATION));
    assertThat(na.path("verdict").asString()).isEqualTo("escalated");
    assertThat(na.path("resultingValue").asString()).isEqualTo("not_applicable_pending_approval");
    String naReview = na.path("reviewId").asString();
    assertThat(AssessmentWorld.task(m, naReview)).as("requester does not see own task").isNull();
    JsonNode sod = problem(decide(m, naReview, "approve"), 403);
    assertThat(sod.path("code").asString()).isIn("SOD_VIOLATION", "PRECONDITION_FAILED");
    assertThat(requirement(m, id, "SDS-1.2").path("approval").asString()).isEqualTo("pending");
    assertThat(decide(world.assessor, naReview, "approve").statusCode()).isEqualTo(200);
    JsonNode decided = requirement(m, id, "SDS-1.2");
    assertThat(decided.path("applicability").asString()).isEqualTo("not_applicable");
    assertThat(decided.path("approval").asString()).isEqualTo("accepted");

    move(m, id, "planning");
    world.askForEvidence(id, "SDS-EV-ENC");
    move(m, id, "collection");
    assertThat(violationCodes(problem(transition(m, id, "testing_authorization"), 422)))
        .contains("LIFECYCLE_NO_TESTS_PLANNED");
    move(m, id, "validation", "verification", "gap_analysis", "reporting");
    // The final review starts from a draft report (LLD section 4).
    assertThat(violationCodes(problem(transition(m, id, "final_review"), 422)))
        .containsExactly("LIFECYCLE_NO_DRAFT_REPORT");
    created(AssessmentWorld.report(m, id, "scope_assessment"));
    assertThat(transition(m, id, "final_review").statusCode()).isEqualTo(422);
    created(AssessmentWorld.report(m, id, "compliance_gap_assessment"));
    move(m, id, "final_review");

    // Phase 1: Satisfied is impossible (no evidence): G2 downgrades.
    JsonNode downgraded =
        ok(propose(world.assessor, id, "SDS-1.1", "finding", "satisfied", "Looks fine"));
    assertThat(downgraded.path("verdict").asString()).isEqualTo("downgraded");
    assertThat(downgraded.path("resultingValue").asString()).isEqualTo("insufficient_evidence");
    assertThat(downgraded.path("violations").valueStream().map(v -> v.path("code").asString()))
        .contains("GUARDRAIL_G2_NO_EVIDENCE");
    // G8: not_satisfied without evidence is refused.
    assertThat(
            violationCodes(
                problem(propose(m, id, "SDS-1.1", "finding", "not_satisfied", "Failed"), 422)))
        .contains("GUARDRAIL_G8_NO_EVIDENCE_FOR_FAILURE");
    // G13 in rationale.
    assertThat(
            violationCodes(
                problem(
                    propose(m, id, "SDS-1.1", "finding", "missing_evidence", "We are certified"),
                    422)))
        .contains("GUARDRAIL_G13_RESTRICTED_VOCABULARY");
    // G14: testing is Core-only (not even accepted by the API contract).
    assertThat(propose(m, id, "SDS-1.1", "testing", "completed", "done").statusCode())
        .isEqualTo(400);

    // Completion is blocked until coverage is complete (G12).
    JsonNode blocked = problem(complete(m, id), 422);
    assertThat(violationCodes(blocked)).contains("GUARDRAIL_G12_COVERAGE_INCOMPLETE");
    JsonNode naFinding = ok(propose(m, id, "SDS-1.2", "finding", "not_applicable", JUSTIFICATION));
    assertThat(naFinding.path("verdict").asString()).isEqualTo("allowed");

    // Per-requirement acceptance (FR-VAL-06) with SoD (G15) and step-up.
    String reqEtag = requirement(m, id, "SDS-1.2").path("etag").asString();
    String acceptBody = "{\"decision\":\"accept\"}";
    HttpResponse<String> self =
        m.browser()
            .post(
                "/api/v1/assessments/" + id + "/requirements/SDS-1.2/acceptance",
                acceptBody,
                Map.of(
                    "If-Match",
                    reqEtag,
                    "X-Step-Up-Assertion",
                    m.key()
                        .approve(
                            m.browser(),
                            "acceptRequirementConclusion",
                            "requirement_status",
                            id + ":SDS-1.2",
                            AssessmentWorld.bound(reqEtag, acceptBody))));
    assertThat(problem(self, 403).path("code").asString()).isEqualTo("GUARDRAIL_G15_SOD_AUTHOR");
    Actor a2 = world.assessor2;
    HttpResponse<String> accepted =
        a2.browser()
            .post(
                "/api/v1/assessments/" + id + "/requirements/SDS-1.2/acceptance",
                acceptBody,
                Map.of(
                    "If-Match",
                    reqEtag,
                    "X-Step-Up-Assertion",
                    a2.key()
                        .approve(
                            a2.browser(),
                            "acceptRequirementConclusion",
                            "requirement_status",
                            id + ":SDS-1.2",
                            AssessmentWorld.bound(reqEtag, acceptBody))));
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
    assertThat(requirement(m, id, "SDS-1.2").path("humanAcceptance").path("acceptedBy").asString())
        .isEqualTo(a2.userId().toString());

    // Coverage counters are deterministic and labelled as not an official score.
    JsonNode coverage = ok(m.browser().get("/api/v1/assessments/" + id + "/coverage"));
    OpenApiSchemas.assertValid("Coverage", coverage);
    assertThat(coverage.path("totalRequirements").asInt()).isEqualTo(2);
    assertThat(coverage.path("notApplicable").asInt()).isEqualTo(1);
    assertThat(coverage.path("outstandingGaps").asInt()).isEqualTo(1);

    // Completion succeeds; the version is immutable (gate 20).
    HttpResponse<String> done = complete(m, id);
    assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
    JsonNode summary = Json.read(done.body());
    assertThat(summary.path("lifecycleState").asString()).isEqualTo("approved_readiness");
    assertThat(summary.path("immutable").asBoolean()).isTrue();

    JsonNode immutable =
        problem(propose(m, id, "SDS-1.1", "finding", "missing_evidence", "late change"), 409);
    assertThat(immutable.path("code").asString()).isEqualTo("VERSION_IMMUTABLE");
    assertThat(problem(scope(m, id, "x", "in", "late"), 409).path("code").asString())
        .isIn("VERSION_IMMUTABLE", "LIFECYCLE_STATE");
    assertThat(problem(transition(m, id, "collection"), 409).path("code").asString())
        .isEqualTo("VERSION_IMMUTABLE");
    move(m, id, "monitoring");

    // The database refuses changes to the closed version even through the transition function.
    String versionId =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid", id);
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
      }
      assertThatThrownBy(
              () -> {
                try (Statement s = c.createStatement()) {
                  s.executeQuery(
                      "SELECT psc.apply_requirement_transition('"
                          + versionId
                          + "', 'SDS-1.1',"
                          + " 'finding', (SELECT row_version FROM psc.requirement_status"
                          + " WHERE version_id = '"
                          + versionId
                          + "' AND requirement_id = 'SDS-1.1'),"
                          + " 'satisfied', 'satisfied', 'allowed', 'core', NULL, NULL, NULL,"
                          + " '{}', '[]', NULL)");
                }
              })
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("psc:");
      c.rollback();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status_history h"
                    + " JOIN psc.assessment_version v ON v.id = h.version_id"
                    + " WHERE v.assessment_id = ?::uuid",
                id))
        .as("history recorded for every change")
        .isGreaterThanOrEqualTo(7);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE event_type = 'requirement.status_changed'"
                    + " AND envelope -> 'relatedIds' ->> 0 = ?",
                id))
        .isGreaterThanOrEqualTo(5);
  }

  @Test
  void theAppRoleCannotWriteStatusesDirectly() throws Exception {
    String id = world.createAssessment(world.manager);
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
      }
      for (String sql :
          List.of(
              "UPDATE psc.requirement_status SET finding = 'not_satisfied'",
              "INSERT INTO psc.requirement_status_history (id, tenant_id, version_id, requirement_id,"
                  + " dimension, from_value, to_value, proposed_value, verdict, source, row_version)"
                  + " SELECT gen_random_uuid(), tenant_id, version_id, requirement_id, 'finding', 'a',"
                  + " 'b', 'b', 'allowed', 'core', 1 FROM psc.requirement_status LIMIT 1",
              "DELETE FROM psc.requirement_status")) {
        assertThatThrownBy(
                () -> {
                  try (Statement s = c.createStatement()) {
                    s.execute("SAVEPOINT x");
                    try {
                      s.executeUpdate(sql);
                    } finally {
                      s.execute("ROLLBACK TO SAVEPOINT x");
                    }
                  }
                })
            .as(sql)
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("permission denied");
      }
      c.rollback();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.requirement_status s JOIN psc.assessment_version v"
                    + " ON v.id = s.version_id WHERE v.assessment_id = ?::uuid"
                    + " AND finding = 'not_assessed'",
                id))
        .isEqualTo(2);
  }

  @Test
  void staleEtagsAndInvalidTransitionsAreRefused() {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    String oldEtag = AssessmentWorld.etag(m, id);
    move(m, id, "discovery");
    HttpResponse<String> stale =
        m.browser()
            .post(
                "/api/v1/assessments/" + id + "/lifecycle-transitions",
                "{\"to\":\"profile_confirmation\"}",
                Map.of("If-Match", oldEtag));
    assertThat(problem(stale, 412).path("code").asString()).isEqualTo("PRECONDITION_FAILED");
    assertThat(violationCodes(problem(transition(m, id, "final_review"), 422)))
        .contains("LIFECYCLE_EDGE_NOT_ALLOWED");
    assertThat(problem(transition(m, id, "approved_readiness"), 409).path("code").asString())
        .isEqualTo("USE_COMPLETION");
    // Requirement row ETag: a stale If-Match on a proposal is 412.
    String reqEtag = requirement(m, id, "SDS-1.1").path("etag").asString();
    ok(propose(m, id, "SDS-1.1", "applicability", "applicable", "Stores data"));
    HttpResponse<String> staleProposal =
        m.browser()
            .post(
                "/api/v1/assessments/" + id + "/requirements/SDS-1.1/proposals",
                "{\"dimension\":\"applicability\",\"proposedValue\":\"conditionally_applicable\","
                    + "\"rationale\":\"x\"}",
                Map.of("If-Match", reqEtag));
    assertThat(problem(staleProposal, 412).path("code").asString())
        .isEqualTo("PRECONDITION_FAILED");
    // Product owners may not move the lifecycle; auditors may not propose.
    Actor auditor = world.actor("readonly_auditor");
    assertThat(transition(world.owner, id, "profile_confirmation").statusCode()).isEqualTo(403);
    assertThat(propose(auditor, id, "SDS-1.2", "applicability", "applicable", "x").statusCode())
        .isEqualTo(403);
  }

  @Test
  void scopeExclusionsByEncryptionAloneAreRejected() {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    move(m, id, "discovery", "profile_confirmation");
    decide(world.owner, profileReview(id), "approve");
    move(m, id, "scoping");
    JsonNode g9 =
        problem(
            scope(m, id, "payments-db", "out", "All stored data is encrypted and tokenized."), 422);
    assertThat(violationCodes(g9)).contains("GUARDRAIL_G9_EXCLUSION_BY_SCOPE_REDUCTION_ONLY");
    JsonNode inScope = AssessmentWorld.created(scope(m, id, "payments-db", "in", "Stores data"));
    assertThat(inScope.path("approvalState").asString()).isEqualTo("not_required");
    // A new decision for the same component supersedes the old one.
    AssessmentWorld.created(scope(m, id, "payments-db", "out", JUSTIFICATION));
    JsonNode decisions = ok(m.browser().get("/api/v1/assessments/" + id + "/scope-decisions"));
    OpenApiSchemas.assertValidResponse("listScopeDecisions", "200", decisions);
    assertThat(decisions).hasSize(1);
    assertThat(decisions.get(0).path("decision").asString()).isEqualTo("out");
  }

  @Test
  void cancellationClosesTheVersionAndItsReviews() {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    move(m, id, "discovery", "profile_confirmation");
    assertThat(transition(world.assessor, id, "cancelled").statusCode()).isEqualTo(403);
    move(m, id, "cancelled");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.review_task WHERE assessment_id = ?::uuid"
                    + " AND status IN ('open', 'assigned')",
                id))
        .isZero();
    assertThat(problem(transition(m, id, "discovery"), 409).path("code").asString())
        .isEqualTo("VERSION_IMMUTABLE");
  }

  @Test
  void anAssessmentWhosePackFailsVerificationCanStillBeCancelled() {
    Actor m = world.manager;
    String id = world.createAssessment(m);
    move(m, id, "discovery");
    String pinned =
        Fixtures.text(
            "SELECT ap.pack_version_id::text FROM psc.assessment_pack ap"
                + " JOIN psc.assessment_version v ON v.id = ap.version_id"
                + " WHERE v.assessment_id = ?::uuid",
            id);
    // A changed bundle hash defeats the verified-version cache, so the next use re-verifies.
    Fixtures.exec("ALTER TABLE psc.pack_version DISABLE TRIGGER USER");
    try {
      Fixtures.exec(
          "UPDATE psc.pack_version SET bundle_sha256 = repeat('0', 64) WHERE id = ?::uuid", pinned);
    } finally {
      Fixtures.exec("ALTER TABLE psc.pack_version ENABLE TRIGGER USER");
    }
    // The assessment stays readable and listed, flagged (ADR-0033 amd. 3) ...
    JsonNode read = ok(m.browser().get("/api/v1/assessments/" + id));
    OpenApiSchemas.assertValid("AssessmentSummary", read);
    assertThat(read.path("packs").get(0).path("integrityFailed").asBoolean()).isTrue();
    assertThat(ok(m.browser().get("/api/v1/assessments")).path("items")).isNotEmpty();
    // ... every other lifecycle change stays refused (ADR-0033 amd. 2) ...
    assertThat(problem(transition(m, id, "profile_confirmation"), 409).path("code").asString())
        .isEqualTo("PACK_INTEGRITY_FAILED");
    // ... but only an eligible role may cancel, and cancelling needs no pack content (amd. 3).
    assertThat(problem(transition(world.assessor, id, "cancelled"), 403).path("code").asString())
        .isEqualTo("NOT_ELIGIBLE");
    move(m, id, "cancelled");
    assertThat(
            Fixtures.text(
                "SELECT lifecycle_state FROM psc.assessment_version WHERE assessment_id = ?::uuid",
                id))
        .isEqualTo("cancelled");
    // ... and the content is still never used: the version export refuses.
    assertThat(
            problem(m.browser().get("/api/v1/assessments/" + id + "/versions/1"), 409)
                .path("code")
                .asString())
        .isEqualTo("PACK_INTEGRITY_FAILED");
    // Reads, lists and refusals raise the platform alert once, not per request.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'packIntegrityFailed'"
                    + " AND details ->> 'packVersionId' = ?",
                pinned))
        .isOne();
  }

  @Test
  void passkeyHelperIsAvailable() {
    assertThat(Passkey.json()).isNotNull();
  }
}
