package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.acceptance;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static com.psc.core.support.AssessmentWorld.scope;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Whoever refuses something says why (FR-REV-04); every judgement has a reason (FR-VAL-02). */
class RequiredReasonsTest extends IntegrationTest {

  private static final String REASON =
      "The component handles marketing content only and is outside the documented boundary.";

  /** Nothing sent, empty, blanks, blanks that are not ASCII, and characters nobody sees. */
  private static final List<String> NO_REASON =
      Arrays.asList(null, "", "  \t\n ", "\u2003\u00a0", "\u200b\u2800\u3164\ufe0f");

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
  }

  private static void refused(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    JsonNode problem = Json.read(response.body());
    OpenApiSchemas.assertValid("Problem", problem);
    assertThat(problem.path("code").asString()).isEqualTo(code);
  }

  /** Passkey approvals this person has used up for an operation. */
  private static long approvalsUsed(Actor by, String action) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.step_up_challenge WHERE user_id = ? AND action = ?"
            + " AND used_at IS NOT NULL",
        by.userId(),
        action);
  }

  private static String task(String reviewId) {
    return Fixtures.text(
        "SELECT status || ' ' || row_version || ' ' || coalesce(decision, '-') || ' '"
            + " || coalesce(rationale, '-') FROM psc.review_task WHERE id = ?::uuid",
        reviewId);
  }

  private String exclusion() {
    String id = world.createAssessment(world.manager);
    move(world.manager, id, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            id);
    // Approving needs no reason.
    ok(decide(world.owner, profile, "approve", null));
    move(world.manager, id, "scoping");
    return created(scope(world.manager, id, "marketing-site", "out", REASON))
        .path("reviewId")
        .asString();
  }

  @Test
  void aReviewIsNotRefusedWithoutAReason() throws Exception {
    String review = exclusion();
    String before = task(review);
    for (String decision : List.of("reject", "request_changes")) {
      for (String none : NO_REASON) {
        refused(decide(world.assessor, review, decision, none), 400, "RATIONALE_REQUIRED");
      }
    }
    assertThat(task(review)).isEqualTo(before);
    assertThat(approvalsUsed(world.assessor, "decideReview")).isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'decideReview'"
                    + " AND subject_id = ?",
                review))
        .isZero();

    // Who may not decide or see it learns nothing new.
    refused(decide(world.manager, review, "reject", null), 403, "SOD_VIOLATION");
    AssessmentWorld other = new AssessmentWorld(port, artifacts.resolve("other"), "sds-1");
    refused(decide(other.assessor, review, "reject", null), 404, "NOT_FOUND");

    ok(decide(world.assessor, review, "request_changes", "Say where it is hosted"));
    ok(decide(world.assessor, review, "reject", "It loads the payment page"));
    assertThat(task(review)).endsWith("reject It loads the payment page");
    assertThat(approvalsUsed(world.assessor, "decideReview")).isEqualTo(2);
  }

  @Test
  void aResultIsNotSentBackWithoutAReason() {
    String id = world.readySds1();
    JsonNode before = requirement(world.manager, id, "SDS-1.2");
    long used = approvalsUsed(world.assessor2, "acceptRequirementConclusion");
    for (String none : NO_REASON) {
      refused(
          acceptance(world.assessor2, id, "SDS-1.2", "reject", none), 400, "RATIONALE_REQUIRED");
    }
    assertThat(requirement(world.manager, id, "SDS-1.2")).isEqualTo(before);
    assertThat(approvalsUsed(world.assessor2, "acceptRequirementConclusion")).isEqualTo(used);

    ok(acceptance(world.assessor2, id, "SDS-1.2", "reject", "The boundary has changed"));
    assertThat(requirement(world.manager, id, "SDS-1.2").path("finding").asString())
        .isEqualTo("assessment_in_progress");
    assertThat(approvalsUsed(world.assessor2, "acceptRequirementConclusion")).isEqualTo(used + 1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.status_proposal WHERE tenant_id = ?"
                    + " AND rationale = 'The boundary has changed'",
                world.tenant.id()))
        .isEqualTo(1);
  }

  /** All seven outcomes of FR-VAL-02; "sufficient" without evidence is lowered (G2). */
  @Test
  void everyOutcomeOfTheEvidenceCheckHasAReason() {
    String id = world.readySds1();
    for (String outcome :
        List.of(
            "insufficient",
            "missing",
            "outdated",
            "conflicting",
            "invalid",
            "specialist_review_required",
            "sufficient")) {
      for (String none : NO_REASON) {
        HttpResponse<String> response =
            propose(world.assessor, id, "SDS-1.1", "evidenceValidation", outcome, none);
        refused(response, 400, none == null ? "INVALID_REQUEST" : "RATIONALE_REQUIRED");
      }
      String why = "Reason for " + outcome;
      ok(propose(world.assessor, id, "SDS-1.1", "evidenceValidation", outcome, why));
      assertThat(requirement(world.manager, id, "SDS-1.1").path("evidenceValidation").asString())
          .isEqualTo("sufficient".equals(outcome) ? "insufficient" : outcome);
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.status_proposal WHERE tenant_id = ? AND rationale = ?"
                      + " AND proposed_value = ?",
                  world.tenant.id(),
                  why,
                  outcome))
          .isEqualTo(1);
    }
  }
}
