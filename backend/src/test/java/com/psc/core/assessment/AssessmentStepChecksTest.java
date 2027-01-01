package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.scope;
import static com.psc.core.support.AssessmentWorld.transition;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * What has to be there before an assessment goes on (ADR-0025 amendment 7), and the two ways back
 * from the scope review (FR-SCOPE-05). The check of the open confirmations is in {@code
 * CriticalRequirementTest}.
 */
class AssessmentStepChecksTest extends IntegrationTest {

  private static final String REASON =
      "The component handles marketing content only and is outside the documented boundary.";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String id;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    id = world.createAssessment(world.manager);
  }

  // ---------- Steps ----------

  private String openReview(String kind) {
    return Fixtures.text(
        "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
            + " AND status IN ('open', 'assigned') AND kind = '"
            + kind
            + "'",
        id);
  }

  private void toScoping() {
    move(world.manager, id, "discovery", "profile_confirmation");
    ok(decide(world.owner, openReview("profile_confirmation"), "approve"));
    move(world.manager, id, "scoping");
  }

  /** Until planning; each requirement applies or not. */
  private void toPlanning(boolean first, boolean second) {
    toScoping();
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    move(world.manager, id, "scope_review", "applicability");
    applies("SDS-1.1", first);
    applies("SDS-1.2", second);
    move(world.manager, id, "planning");
  }

  private void applies(String requirement, boolean yes) {
    JsonNode verdict =
        ok(
            propose(
                world.manager,
                id,
                requirement,
                "applicability",
                yes ? "applicable" : "not_applicable",
                REASON));
    if (!yes) {
      ok(decide(world.assessor, verdict.path("reviewId").asString(), "approve"));
    }
  }

  /** The step is refused with this code; the page says the same. Returns the message. */
  private String stopped(String to, String code) {
    HttpResponse<String> response = transition(world.manager, id, to);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    JsonNode problem = Json.read(response.body());
    OpenApiSchemas.assertValid("Problem", problem);
    assertThat(problem.path("violations")).hasSize(1);
    JsonNode violation = problem.path("violations").get(0);
    assertThat(violation.path("code").asString()).isEqualTo(code);
    assertThat(blocking(to)).hasToString(problem.path("violations").toString());
    return violation.path("message").asString();
  }

  private JsonNode blocking(String to) {
    return ok(world.manager.browser().get("/api/v1/assessments/" + id + "/progress"))
        .path("nextSteps")
        .valueStream()
        .filter(step -> step.path("to").asString().equals(to))
        .findFirst()
        .orElseThrow()
        .path("blocking");
  }

  private String recorded(String to) {
    return Fixtures.text(
        "SELECT h.predicates::text FROM psc.lifecycle_history h"
            + " JOIN psc.assessment_version v ON v.id = h.version_id"
            + " WHERE v.assessment_id = ?::uuid AND h.to_state = '"
            + to
            + "' ORDER BY h.created_at DESC LIMIT 1",
        id);
  }

  // ---------- Before the collection and the validation ----------

  @Test
  void collectingStartsWithARequestAndEndsWhenEveryRequirementWasAskedFor() {
    toPlanning(true, true);
    stopped("collection", "LIFECYCLE_NO_EVIDENCE_REQUESTED");
    world.askForEvidence(id, "SDS-EV-ENC");
    assertThat(blocking("collection")).isEmpty();
    move(world.manager, id, "collection");
    assertThat(recorded("collection")).contains("plans_saved", "\"met\"");

    assertThat(stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED"))
        .startsWith("1 ")
        .contains("SDS-1.2")
        .doesNotContain("SDS-1.1");
    world.askForEvidence(id, "SDS-EV-KEYREV");
    assertThat(blocking("validation")).isEmpty();
    move(world.manager, id, "validation");
    assertThat(recorded("validation"))
        .contains("collection_attempted")
        .doesNotContain("not_yet_available");
  }

  @Test
  void aPersonMayRecordThatEvidenceIsMissing() {
    toPlanning(true, true);
    world.askForEvidence(id, "SDS-EV-ENC");
    move(world.manager, id, "collection");
    // Any other judgement is no answer to the question whether anybody asked.
    ok(propose(world.assessor, id, "SDS-1.2", "evidenceValidation", "outdated", "From 2019"));
    stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED");
    ok(
        propose(
            world.assessor,
            id,
            "SDS-1.2",
            "evidenceValidation",
            "missing",
            "No key was ever reviewed, so there is no record"));
    assertThat(blocking("validation")).isEmpty();
    // The same said by anything but a person does not count (no code does that today), nor
    // without a reason, as it was possible before.
    said("core", "No record");
    stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED");
    for (String nothing : List.of("", " \n ", "\u200b", "\u2800")) {
      said("human", nothing);
      stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED");
    }
    // The way on is to say the same again with a reason. Other judgements cannot be repeated.
    ok(propose(world.assessor, id, "SDS-1.2", "evidenceValidation", "missing", "No record"));
    assertThat(blocking("validation")).isEmpty();
    ok(propose(world.assessor, id, "SDS-1.1", "evidenceValidation", "outdated", "From 2019"));
    var again = propose(world.assessor, id, "SDS-1.1", "evidenceValidation", "outdated", "Again");
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(again.body()).contains("NO_CHANGE");
    move(world.manager, id, "validation");
  }

  private void said(String source, String why) {
    Fixtures.exec("ALTER TABLE psc.status_proposal DISABLE TRIGGER USER");
    try {
      Fixtures.exec(
          "UPDATE psc.status_proposal SET source = ?, rationale = ? WHERE tenant_id = ?"
              + " AND proposed_value = 'missing'",
          source,
          why,
          world.tenant.id());
    } finally {
      Fixtures.exec("ALTER TABLE psc.status_proposal ENABLE TRIGGER USER");
    }
  }

  /** Where a person said of every requirement that there is nothing, nobody has to ask. */
  @Test
  void whereEverythingIsMissingThereIsNothingToAskForEither() {
    toPlanning(true, true);
    for (String requirement : List.of("SDS-1.1", "SDS-1.2")) {
      stopped("collection", "LIFECYCLE_NO_EVIDENCE_REQUESTED");
      ok(propose(world.assessor, id, requirement, "evidenceValidation", "missing", "None kept"));
    }
    move(world.manager, id, "collection", "validation");
  }

  @Test
  void whatDoesNotApplyNeedsNoEvidence() {
    toPlanning(true, false);
    // The one that applies still counts.
    stopped("collection", "LIFECYCLE_NO_EVIDENCE_REQUESTED");
    world.askForEvidence(id, "SDS-EV-ENC");
    move(world.manager, id, "collection", "validation");
  }

  /** Nor does a proposal help that nobody has approved, or going back to "undetermined". */
  @Test
  void anUnapprovedNotApplicableIsNoWayAround() {
    toPlanning(true, true);
    world.askForEvidence(id, "SDS-EV-ENC");
    move(world.manager, id, "collection");
    ok(propose(world.manager, id, "SDS-1.2", "applicability", "undetermined", "Not sure"));
    stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED");
    String review =
        ok(propose(world.manager, id, "SDS-1.2", "applicability", "not_applicable", REASON))
            .path("reviewId")
            .asString();
    stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED");
    ok(decide(world.assessor, review, "reject"));
    stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED");
    review =
        ok(propose(world.manager, id, "SDS-1.2", "applicability", "not_applicable", REASON))
            .path("reviewId")
            .asString();
    // Not by the person who rejected it before: they had a part in the value of today.
    ok(decide(world.assessor2, review, "approve"));
    move(world.manager, id, "validation");
  }

  @Test
  void whoeverComesFromTheRepairsNeedsTheEvidenceToo() {
    toPlanning(true, true);
    world.askForEvidence(id, "SDS-EV-ENC");
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'remediation'"
            + " WHERE assessment_id = ?::uuid",
        id);
    assertThat(stopped("validation", "LIFECYCLE_EVIDENCE_NOT_REQUESTED")).contains("SDS-1.2");
    world.askForEvidence(id, "SDS-EV-KEYREV");
    move(world.manager, id, "validation");
  }

  @Test
  void whereNothingAppliesThereIsNothingToAskFor() {
    toPlanning(false, false);
    move(world.manager, id, "collection", "validation", "verification", "gap_analysis");
    assertThat(recorded("gap_analysis")).contains("verifications_recorded", "\"met\"");
  }

  // ---------- The two ways back from the scope review (FR-SCOPE-05) ----------

  private String exclusion(String justification) {
    return created(scope(world.manager, id, "marketing-site", "out", justification))
        .path("reviewId")
        .asString();
  }

  private String scopeHistory() {
    return Fixtures.text(
        "SELECT string_agg(s.approval_state || ':' || s.justification, '|' ORDER BY s.created_at)"
            + " FROM psc.scope_decision s JOIN psc.assessment_version v ON v.id = s.version_id"
            + " WHERE v.assessment_id = ?::uuid",
        id);
  }

  private long visits(String state) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.lifecycle_history h"
            + " JOIN psc.assessment_version v ON v.id = h.version_id"
            + " WHERE v.assessment_id = ?::uuid AND h.to_state = ?",
        id,
        state);
  }

  @Test
  void aRejectedExclusionIsJustifiedAnewWithoutAnotherDiscovery() {
    toScoping();
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    String first = exclusion(REASON);
    move(world.manager, id, "scope_review");
    ok(decide(world.assessor, first, "reject", "Does it send anything to the payment page?"));
    stopped("applicability", "LIFECYCLE_SCOPE_NOT_APPROVED");
    move(world.manager, id, "scoping");
    String better = "The site only shows texts and has no connection to the payment page.";
    String second = exclusion(better);
    move(world.manager, id, "scope_review");
    stopped("applicability", "LIFECYCLE_SCOPE_NOT_APPROVED");
    ok(decide(world.assessor, second, "approve"));
    move(world.manager, id, "applicability");

    assertThat(visits("discovery")).isEqualTo(1);
    assertThat(visits("profile_confirmation")).isEqualTo(1);
    // The first decision and why it was rejected stay readable.
    assertThat(scopeHistory()).contains(REASON).contains("accepted:" + better);
    JsonNode rejected = ok(world.assessor.browser().get("/api/v1/reviews/" + first));
    assertThat(rejected.path("decision").asString()).isEqualTo("reject");
    assertThat(rejected.path("comment").asString()).startsWith("Does it send anything");
  }

  @Test
  void missingFactsLeadBackToTheDiscoveryAndASecondConfirmation() {
    toScoping();
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    String first = exclusion(REASON);
    move(world.manager, id, "scope_review");
    ok(decide(world.assessor, first, "reject", "Nobody said where the site is hosted"));
    move(world.manager, id, "discovery", "profile_confirmation");
    // The confirmation from before does not count for the new facts.
    stopped("scoping", "LIFECYCLE_PROFILE_NOT_DECIDED");
    String again = openReview("profile_confirmation");
    assertThat(decide(world.manager, again, "approve").statusCode()).isIn(403, 412);
    ok(decide(world.owner, again, "approve"));
    move(world.manager, id, "scoping");
    String second = exclusion(REASON + " It is hosted by another company.");
    move(world.manager, id, "scope_review");
    ok(decide(world.assessor, second, "approve"));
    move(world.manager, id, "applicability");
    assertThat(visits("discovery")).isEqualTo(2);
    assertThat(List.of(scopeHistory().split("\\|"))).hasSize(3);
  }
}
