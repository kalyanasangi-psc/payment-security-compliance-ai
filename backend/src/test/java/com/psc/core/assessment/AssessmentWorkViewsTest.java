package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.bound;
import static com.psc.core.support.AssessmentWorld.complete;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.requirement;
import static com.psc.core.support.AssessmentWorld.scope;
import static com.psc.core.support.AssessmentWorld.task;
import static com.psc.core.support.AssessmentWorld.transition;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** What people see to work through an assessment: next steps, a requirement and a review. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class AssessmentWorkViewsTest extends IntegrationTest {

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

  private JsonNode progress(Actor by) {
    JsonNode body = ok(by.browser().get("/api/v1/assessments/" + id + "/progress"));
    OpenApiSchemas.assertValidResponse("getAssessmentProgress", "200", body);
    return body;
  }

  /** The next steps with the codes that block each. */
  private Map<String, List<String>> steps() {
    Map<String, List<String>> steps = new LinkedHashMap<>();
    for (JsonNode step : progress(world.manager).path("nextSteps")) {
      steps.put(
          step.path("to").asString(),
          step.path("blocking").valueStream().map(b -> b.path("code").asString()).toList());
    }
    return steps;
  }

  private JsonNode review(Actor by, String reviewId) {
    JsonNode body = ok(by.browser().get("/api/v1/reviews/" + reviewId));
    OpenApiSchemas.assertValidResponse("getReview", "200", body);
    return body;
  }

  private JsonNode requirementPage(Actor by, String requirementId) {
    JsonNode body =
        ok(by.browser().get("/api/v1/assessments/" + id + "/requirements/" + requirementId));
    OpenApiSchemas.assertValidResponse("getRequirement", "200", body);
    return body;
  }

  private static Map<String, String> details(JsonNode review) {
    Map<String, String> details = new LinkedHashMap<>();
    review
        .path("details")
        .forEach(d -> details.put(d.path("name").asString(), d.path("value").asString()));
    return details;
  }

  private static String email(Actor actor) {
    return Fixtures.text(
        "SELECT email FROM psc.app_user WHERE id = ?::uuid", actor.userId().toString());
  }

  private String liveReview(String kind) {
    return Fixtures.text(
        "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
            + " AND status IN ('open', 'assigned') AND kind = '"
            + kind
            + "'",
        id);
  }

  private void confirmProfile() {
    move(world.manager, id, "discovery", "profile_confirmation");
    assertThat(decide(world.owner, liveReview("profile_confirmation"), "approve").statusCode())
        .isEqualTo(200);
  }

  @Test
  void theNextStepsNameWhatStillBlocksThem() {
    assertThat(steps()).isEqualTo(Map.of("discovery", List.of()));
    assertThat(progress(world.manager).path("cancellable").asBoolean()).isTrue();
    move(world.manager, id, "discovery", "profile_confirmation");
    assertThat(steps())
        .isEqualTo(
            Map.of(
                "scoping", List.of("LIFECYCLE_PROFILE_NOT_DECIDED"),
                "discovery", List.of("LIFECYCLE_PROFILE_NOT_DECIDED")));
    // The preview and the transition itself give the same answer.
    HttpResponse<String> refused = transition(world.manager, id, "scoping");
    assertThat(refused.statusCode()).isEqualTo(422);
    assertThat(Json.read(refused.body()).path("violations").get(0).path("code").asString())
        .isEqualTo("LIFECYCLE_PROFILE_NOT_DECIDED");
    assertThat(decide(world.owner, liveReview("profile_confirmation"), "approve").statusCode())
        .isEqualTo(200);
    assertThat(steps()).containsEntry("scoping", List.of());
    move(world.manager, id, "scoping");
    assertThat(steps()).isEqualTo(Map.of("scope_review", List.of("LIFECYCLE_NO_SCOPE_DECISIONS")));
    move(world.manager, id, "cancelled");
    assertThat(progress(world.manager).path("cancellable").asBoolean()).isFalse();
    assertThat(steps()).isEmpty();
  }

  @Test
  void completionIsAStepOfItsOwnWithItsBlockers() {
    id = world.completeSds1();
    assertThat(steps()).isEqualTo(Map.of("monitoring", List.of()));
    // The same path stopped before the end: what completion lacks is listed.
    id = world.createAssessment(world.manager);
    confirmProfile();
    move(world.manager, id, "scoping");
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    move(world.manager, id, "scope_review", "applicability");
    assertThat(steps())
        .isEqualTo(Map.of("planning", List.of("LIFECYCLE_APPLICABILITY_UNDETERMINED")));
    for (String requirement : List.of("SDS-1.1", "SDS-1.2")) {
      ok(propose(world.manager, id, requirement, "applicability", "applicable", "Data is stored"));
    }
    move(world.manager, id, "planning");
    world.askForEvidence(id, "SDS-EV-ENC");
    world.askForEvidence(id, "SDS-EV-KEYREV");
    move(world.manager, id, "collection", "validation", "verification");
    move(world.manager, id, "gap_analysis", "reporting");
    assertThat(steps()).containsEntry("final_review", List.of("LIFECYCLE_NO_DRAFT_REPORT"));
    created(AssessmentWorld.report(world.manager, id, "compliance_gap_assessment"));
    move(world.manager, id, "final_review");
    JsonNode first = progress(world.manager).path("nextSteps").get(0);
    assertThat(first.path("to").asString()).isEqualTo("approved_readiness");
    assertThat(first.path("completion").asBoolean()).isTrue();
    assertThat(steps())
        .containsEntry("approved_readiness", List.of("GUARDRAIL_G12_COVERAGE_INCOMPLETE"))
        .containsEntry("collection", List.of());
  }

  @Test
  void aReviewShowsWhatIsProposedWhyAndByWhom() {
    move(world.manager, id, "discovery", "profile_confirmation");
    JsonNode profile = review(world.owner, liveReview("profile_confirmation"));
    assertThat(profile.path("title").asString()).isEqualTo("Readiness");
    assertThat(details(profile))
        .containsEntry("product", "P")
        .containsEntry("environment", "Prod")
        .containsEntry("environment_kind", "production")
        .containsEntry("pack", world.packId + " " + world.pack.packVersion());
    assertThat(profile.path("requestedBy").asString()).isEqualTo(email(world.manager));
    assertThat(profile.path("refusal").isNull()).isTrue();
    // Who asked may not decide; an assessor may not confirm a profile.
    JsonNode asker = review(world.manager, liveReview("profile_confirmation"));
    assertThat(asker.path("refusal").asString()).isEqualTo("SOD_VIOLATION");
    assertThat(asker.path("requestedByMe").asBoolean()).isTrue();
    // Enough to take a task and to open its assessment.
    assertThat(asker.path("myUserId").asString()).isEqualTo(world.manager.userId().toString());
    assertThat(asker.path("task").path("organizationId").asString())
        .isEqualTo(
            Fixtures.text(
                "SELECT organization_id::text FROM psc.product WHERE tenant_id = ?",
                world.tenant.id()));
    assertThat(
            review(world.assessor, liveReview("profile_confirmation")).path("refusal").asString())
        .isEqualTo("NOT_ELIGIBLE");
    assertThat(decide(world.owner, liveReview("profile_confirmation"), "approve").statusCode())
        .isEqualTo(200);

    move(world.manager, id, "scoping");
    String exclusion =
        created(scope(world.manager, id, "marketing-site", "out", REASON))
            .path("reviewId")
            .asString();
    JsonNode scope = review(world.assessor, exclusion);
    assertThat(scope.path("title").asString()).isEqualTo("marketing-site");
    assertThat(details(scope))
        .isEqualTo(
            Map.of(
                "category",
                "Outside the demo service",
                "decision",
                "out",
                "source",
                "human",
                "reason",
                REASON,
                "scope_evidence",
                "network-plan.pdf"));
    JsonNode queued = task(world.assessor, exclusion);
    assertThat(queued.path("subject").asString()).isEqualTo("marketing-site");
    assertThat(queued.path("assessmentName").asString()).isEqualTo("Readiness");
    move(world.manager, id, "scope_review");
    assertThat(decide(world.assessor, exclusion, "approve").statusCode()).isEqualTo(200);
    JsonNode decided = review(world.manager, exclusion);
    assertThat(decided.path("decision").asString()).isEqualTo("approve");
    assertThat(decided.path("comment").asString()).isEqualTo("Reviewed");
    assertThat(decided.path("decidedBy").asString()).isEqualTo(email(world.assessor));

    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    move(world.manager, id, "applicability");
    String pending =
        ok(propose(world.manager, id, "SDS-1.2", "applicability", "not_applicable", REASON))
            .path("reviewId")
            .asString();
    JsonNode requirement = review(world.assessor, pending);
    assertThat(requirement.path("title").asString()).isEqualTo("Review keys annually");
    assertThat(details(requirement))
        .containsEntry("requirement", "SDS-1.2")
        .containsEntry("previous_value", "undetermined")
        .containsEntry("proposed_value", "not_applicable")
        .containsEntry("source", "human")
        .containsEntry("reason", REASON);
  }

  @Test
  void aRequestForChangesKeepsItsCommentForTheProposer() {
    confirmProfile();
    move(world.manager, id, "scoping");
    String exclusion =
        created(scope(world.manager, id, "marketing-site", "out", REASON))
            .path("reviewId")
            .asString();
    assertThat(decide(world.assessor, exclusion, "request_changes").statusCode()).isEqualTo(200);
    JsonNode review = review(world.manager, exclusion);
    assertThat(review.path("task").path("status").asString()).isEqualTo("open");
    assertThat(review.path("comment").asString()).isEqualTo("Reviewed");
    assertThat(review.path("decision").isNull()).isTrue();
    // A second request for changes and the decision replace no earlier comment.
    assertThat(decide(world.assessor2, exclusion, "request_changes").statusCode()).isEqualTo(200);
    assertThat(decide(world.assessor, exclusion, "approve").statusCode()).isEqualTo(200);
    assertThat(
            review(world.manager, exclusion)
                .path("requestedChanges")
                .valueStream()
                .map(c -> c.path("writtenBy").asString() + ": " + c.path("text").asString()))
        .containsExactly(
            email(world.assessor) + ": Reviewed", email(world.assessor2) + ": Reviewed");
  }

  /** Whoever completes confirms the results they saw (security review of M2 part 1, L4). */
  @Test
  void completionIsRefusedWhenTheResultsChangedSinceTheyWereShown() {
    id = world.readySds1();
    JsonNode seen = progress(world.manager).path("results");
    assertThat(seen.path("findings").path("not_applicable").asInt()).isEqualTo(1);
    assertThat(seen.path("findings").path("insufficient_evidence").asInt()).isEqualTo(1);
    ok(
        propose(
            world.assessor, id, "SDS-1.1", "finding", "missing_evidence", "Nothing was uploaded"));
    String before = "{\"resultsFingerprint\":\"" + seen.path("fingerprint").asString() + "\"}";
    HttpResponse<String> refused = complete(world.manager, id, before);
    assertThat(refused.statusCode()).isEqualTo(409);
    assertThat(Json.read(refused.body()).path("code").asString()).isEqualTo("RESULTS_CHANGED");
    String now =
        "{\"resultsFingerprint\":\""
            + progress(world.manager).path("results").path("fingerprint").asString()
            + "\"}";
    assertThat(complete(world.manager, id, "{\"resultsFingerprint\":\"x\"}").statusCode())
        .isEqualTo(400);
    HttpResponse<String> done = complete(world.manager, id, now);
    assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
  }

  @Test
  void aRequirementShowsItsTextProposalsAndChanges() {
    assertThat(requirement(world.manager, id, "SDS-1.2").path("title").asString())
        .isEqualTo("Review keys annually");
    confirmProfile();
    move(world.manager, id, "scoping");
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    move(world.manager, id, "scope_review", "applicability");
    ok(propose(world.manager, id, "SDS-1.2", "applicability", "applicable", "Keys are used"));
    JsonNode page = requirementPage(world.assessor, "SDS-1.2");
    assertThat(page.path("text").asString())
        .isEqualTo("Encryption keys are reviewed at least annually.");
    assertThat(page.path("procedures").get(0).path("procedureId").asString())
        .isEqualTo("SDS-1.2.a");
    JsonNode proposal = page.path("proposals").get(0);
    assertThat(proposal.path("rationale").asString()).isEqualTo("Keys are used");
    assertThat(proposal.path("author").asString()).isEqualTo(email(world.manager));
    assertThat(proposal.path("byMe").asBoolean()).isFalse();
    assertThat(page.path("changes").get(0).path("to").asString()).isEqualTo("applicable");
    // The address is for people who decide reviews; an auditor sees the proposal without it.
    Actor auditor = world.actor("readonly_auditor");
    assertThat(requirementPage(auditor, "SDS-1.2").path("proposals").get(0).path("author").isNull())
        .isTrue();
    // The group requirement is not assessed itself.
    assertThat(
            world
                .manager
                .browser()
                .get("/api/v1/assessments/" + id + "/requirements/SDS-1")
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void normativeTextStaysAwayWhereTheLicenceDoesNotPermitIt() throws Exception {
    world =
        new AssessmentWorld(
            port,
            artifacts,
            "sds-1",
            pack ->
                PackFixtures.edit(
                    PackFixtures.edit(
                        // Guidance is text too: without the licence a pack may not carry it.
                        PackFixtures.withoutKnowledge(pack),
                        "manifest.json",
                        manifest -> {
                          ((ObjectNode) manifest.path("licensing")).put("fullTextPermitted", false);
                          return manifest;
                        }),
                    "catalogue.json",
                    catalogue -> {
                      catalogue.put("fullTextPermitted", false);
                      catalogue
                          .path("requirements")
                          .forEach(r -> ((ObjectNode) r).remove("normativeText"));
                      return catalogue;
                    }));
    id = world.createAssessment(world.manager);
    JsonNode page = requirementPage(world.manager, "SDS-1.2");
    assertThat(page.path("text").isNull()).isTrue();
    assertThat(page.path("title").asString()).isEqualTo("Review keys annually");
  }

  @Test
  void nobodyElseSeesTheWork() throws Exception {
    move(world.manager, id, "discovery", "profile_confirmation");
    String reviewId = liveReview("profile_confirmation");
    List<String> paths =
        List.of(
            "/api/v1/assessments/" + id + "/progress",
            "/api/v1/assessments/" + id + "/requirements/SDS-1.1",
            "/api/v1/reviews/" + reviewId);
    Users.SignedIn outsider = Users.signIn(port, Fixtures.tenant("workviews"), "org_admin");
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    for (String path : paths) {
      assertThat(outsider.browser().get(path).statusCode()).as(path).isEqualTo(404);
      assertThat(elsewhere.browser().get(path).statusCode()).as(path).isEqualTo(404);
    }
    // Who asked for a review is shown to the roles that decide reviews only.
    for (String role : List.of("evidence_contributor", "readonly_auditor")) {
      Actor reader = world.actor(role);
      assertThat(reader.browser().get(paths.get(0)).statusCode()).isEqualTo(200);
      assertThat(reader.browser().get(paths.get(1)).statusCode()).isEqualTo(200);
      assertThat(reader.browser().get(paths.get(2)).statusCode()).as(role).isEqualTo(403);
    }
  }

  @Test
  void textWithProhibitedDataIsRefusedAndNotStored() {
    String card = "Paid with 4111 1111 " + "1111 1111 as an example";
    refused(
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + id + "/lifecycle-transitions",
                "{\"to\":\"discovery\",\"rationale\":\"" + card + "\"}",
                Map.of("If-Match", AssessmentWorld.etag(world.manager, id))));
    confirmProfile();
    move(world.manager, id, "scoping");
    // Invisible and direction-changing characters would make one component look like another.
    for (String hidden : List.of("\u200b", "\u202e")) {
      assertThat(scope(world.manager, id, "payment" + hidden + "api", "in", REASON).statusCode())
          .isEqualTo(400);
    }
    refused(scope(world.manager, id, "payment-api", "in", card));
    refused(scope(world.manager, id, card, "in", "It stores the demo data"));
    String exclusion =
        created(scope(world.manager, id, "marketing-site", "out", REASON))
            .path("reviewId")
            .asString();
    move(world.manager, id, "scope_review");
    String body = "{\"decision\":\"reject\",\"rationale\":\"" + card + "\"}";
    String etag = task(world.assessor, exclusion).path("etag").asString();
    refused(
        world
            .assessor
            .browser()
            .post(
                "/api/v1/reviews/" + exclusion + "/decision",
                body,
                Map.of(
                    "If-Match",
                    etag,
                    "X-Step-Up-Assertion",
                    world
                        .assessor
                        .key()
                        .approve(
                            world.assessor.browser(),
                            "decideReview",
                            "review_task",
                            exclusion,
                            bound(etag, body)))));
    assertThat(decide(world.assessor, exclusion, "approve").statusCode()).isEqualTo(200);
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    move(world.manager, id, "applicability");
    refused(propose(world.manager, id, "SDS-1.1", "applicability", "applicable", card));
    for (String table :
        List.of("scope_decision", "status_proposal", "review_task", "audit_event")) {
      assertThat(
              Fixtures.text(
                  "SELECT count(*)::text FROM psc."
                      + table
                      + " t WHERE t.tenant_id = ?::uuid AND t::text LIKE '%4111 1111%'",
                  world.tenant.id().toString()))
          .as(table)
          .isEqualTo("0");
    }
  }

  private static void refused(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    assertThat(Json.read(response.body()).path("violations").get(0).path("code").asString())
        .isEqualTo("TEXT_PROHIBITED_DATA");
    assertThat(response.body()).doesNotContain("4111");
  }
}
