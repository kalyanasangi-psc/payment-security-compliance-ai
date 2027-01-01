package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.evidence;
import static com.psc.core.support.AssessmentWorld.fact;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
import static com.psc.core.support.AssessmentWorld.scope;
import static com.psc.core.support.AssessmentWorld.transition;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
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

/**
 * What an assessment rests on (FR-ARCH-05), what a change concerns (FR-ARCH-06, FR-CONT-03) and
 * evidence for what is out of scope (FR-SCOPE-01, FR-SCOPE-02).
 */
class AssessmentProfileTest extends IntegrationTest {

  private static final String WHY =
      "The component handles marketing content only and is outside the documented boundary.";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private Actor manager;
  private String id;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    manager = world.manager;
    id = world.createAssessment(manager);
  }

  private static Map<String, Object> element(int no, String type, String name) {
    return Map.of("elementId", "c-" + no, "type", type, "name", name);
  }

  /** A shop with its database, connected by a data flow, and a wiki that stands alone. */
  private String shop(String databaseType, boolean confirm, String... more) {
    JsonNode versions =
        ok(
            manager
                .browser()
                .get("/api/v1/environments/" + world.environmentId + "/architecture-versions"));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("basedOn", versions.get(0).path("architectureVersionId").asString());
    List<Map<String, Object>> elements = new java.util.ArrayList<>();
    elements.add(element(1, "application", "shop"));
    elements.add(element(2, databaseType, "orders"));
    elements.add(element(3, "service", "wiki"));
    for (String name : more) {
      elements.add(element(elements.size() + 1, "service", name));
    }
    body.put("elements", elements);
    body.put("relationships", List.of());
    body.put(
        "dataFlows",
        List.of(
            Map.of(
                "flowId",
                "f-1",
                "kind",
                "sensitive",
                "dataTypes",
                List.of("personal_data"),
                "path",
                List.of("c-1", "c-2"))));
    body.put("trustBoundaries", List.of());
    return world.saveArchitecture(body, confirm);
  }

  private String open(String kind) {
    return Fixtures.text(
        "SELECT string_agg(id::text, ',' ORDER BY subject_ref) FROM psc.review_task"
            + " WHERE assessment_id = ?::uuid AND kind = ? AND status IN ('open', 'assigned')",
        id,
        kind);
  }

  private void toScoping() {
    move(manager, id, "discovery", "profile_confirmation");
    assertThat(decide(world.owner, open("profile_confirmation"), "approve").statusCode())
        .isEqualTo(200);
    move(manager, id, "scoping");
  }

  private JsonNode profile() {
    JsonNode view = ok(manager.browser().get("/api/v1/assessments/" + id + "/profile"));
    OpenApiSchemas.assertValid("AssessmentProfile", view);
    return view;
  }

  private HttpResponse<String> update(Actor by, String architecture) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + id + "/profile",
            "{\"architectureVersionId\":\"" + architecture + "\"}");
  }

  private static List<String> texts(JsonNode list) {
    return list.valueStream().map(JsonNode::asString).toList();
  }

  private static void blocked(HttpResponse<String> response, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
    assertThat(response.body()).contains(code);
  }

  /** Proposes an exclusion, without evidence if there are no ids. */
  private JsonNode exclude(String component, List<String> evidenceIds) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("componentRef", component);
    body.put("decision", "out");
    body.put("justification", WHY);
    String category = AssessmentWorld.category(manager, id, "out");
    if (category != null) {
      body.put("category", category);
    }
    body.put("evidenceIds", evidenceIds);
    return created(
        manager
            .browser()
            .post(
                "/api/v1/assessments/" + id + "/scope-decisions",
                Passkey.json().writeValueAsString(body)));
  }

  private HttpResponse<String> attach(Actor by, String decision, String evidence) {
    return by.browser()
        .post(
            "/api/v1/assessments/" + id + "/scope-decisions/" + decision + "/evidence",
            "{\"evidenceIds\":[\"" + evidence + "\"]}");
  }

  @Test
  void theProfileIsFixedWhenItIsConfirmed() {
    final String first = shop("database", true);
    assertThat(profile().path("architecture").isNull()).isTrue();
    toScoping();
    JsonNode fixed = profile();
    assertThat(fixed.path("architecture").path("architectureVersionId").asString())
        .isEqualTo(first);
    assertThat(fixed.path("current").asBoolean()).isTrue();
    JsonNode exported = ok(manager.browser().get("/api/v1/assessments/" + id + "/versions/1"));
    assertThat(exported.path("architectureVersionId").asString()).isEqualTo(first);

    // A version that nobody confirmed changes nothing; a confirmed one is named, not taken over.
    shop("cloud_resource", false);
    assertThat(profile().path("current").asBoolean()).isTrue();
    String second = shop("application", true);
    JsonNode changed = profile();
    assertThat(changed.path("architecture").path("architectureVersionId").asString())
        .isEqualTo(first);
    assertThat(changed.path("latestArchitecture").path("architectureVersionId").asString())
        .isEqualTo(second);
    assertThat(changed.path("current").asBoolean()).isFalse();
    assertThat(texts(changed.path("affectedComponents"))).containsExactly("orders");
  }

  @Test
  void whatChangedAfterTheQuestionIsAskedAgain() {
    shop("database", true);
    move(manager, id, "discovery", "profile_confirmation");
    String asked = open("profile_confirmation");
    JsonNode shown = ok(world.owner.browser().get("/api/v1/reviews/" + asked));
    assertThat(shown.toString()).contains("architecture_version", "orders, shop, wiki");
    // An administrator may open the question, but reads no architecture elsewhere either.
    JsonNode counted = ok(world.admin.browser().get("/api/v1/reviews/" + asked));
    assertThat(counted.toString()).contains("\"components\"").doesNotContain("orders", "wiki");
    created(fact(manager, id, "environment.manages_keys", null, true));
    blocked(decide(world.owner, asked, "approve"), "PROFILE_CHANGED");
    ok(decide(world.owner, asked, "reject"));
    move(manager, id, "discovery", "profile_confirmation");
    asked = open("profile_confirmation");
    assertThat(asked).doesNotContain(",");
    shop("cloud_resource", true);
    blocked(decide(world.owner, asked, "approve"), "PROFILE_CHANGED");
    assertThat(profile().path("architecture").isNull()).isTrue();
  }

  @Test
  void aComponentThatComesLaterNeedsADecisionToo() {
    shop("database", true);
    toScoping();
    for (String component : List.of("shop", "orders", "wiki")) {
      created(scope(manager, id, component, "in", "It handles orders"));
    }
    move(manager, id, "scope_review", "applicability");
    ok(update(manager, shop("database", true, "mailer")));
    HttpResponse<String> stopped = transition(manager, id, "planning");
    blocked(stopped, "LIFECYCLE_COMPONENTS_UNDECIDED");
    assertThat(stopped.body()).contains("mailer");
  }

  @Test
  void withoutAConfirmedArchitectureNobodyIsAskedToConfirmTheProfile() {
    Fixtures.exec("ALTER TABLE psc.architecture_decision DISABLE TRIGGER USER");
    Fixtures.exec("DELETE FROM psc.architecture_decision WHERE tenant_id = ?", world.tenant.id());
    Fixtures.exec("ALTER TABLE psc.architecture_decision ENABLE TRIGGER USER");
    move(manager, id, "discovery");
    blocked(transition(manager, id, "profile_confirmation"), "LIFECYCLE_NO_ARCHITECTURE");
  }

  @Test
  void everyComponentNeedsADecisionBeforeScopeReviewEnds() {
    shop("database", true);
    toScoping();
    created(scope(manager, id, "SHOP", "in", "It takes the orders"));
    move(manager, id, "scope_review");
    HttpResponse<String> left = transition(manager, id, "applicability");
    blocked(left, "LIFECYCLE_COMPONENTS_UNDECIDED");
    assertThat(left.body()).contains("orders, wiki");
    assertThat(texts(profile().path("undecidedComponents"))).containsExactly("orders", "wiki");
    JsonNode orders = created(scope(manager, id, "orders", "in", "It keeps the orders"));
    // What the architecture says of it: connected with the shop, and which kind of data.
    assertThat(texts(orders.path("connectedInScope"))).containsExactly("shop");
    assertThat(texts(orders.path("dataTypes"))).containsExactly("personal_data");
    created(scope(manager, id, "wiki", "in", "It describes the shop"));
    move(manager, id, "applicability");
  }

  @Test
  void anExclusionNeedsEvidenceAndAPersonWhoBroughtNone() {
    shop("database", true);
    toScoping();
    JsonNode wiki = exclude("wiki", List.of());
    final String decision = wiki.path("scopeDecisionId").asString();
    String review = wiki.path("reviewId").asString();
    HttpResponse<String> refused = decide(world.assessor, review, "approve");
    blocked(refused, "SCOPE_EVIDENCE_MISSING");

    // Evidence of another assessment, or none at all, does not count.
    String other = world.createAssessment(manager);
    for (String foreign :
        List.of(evidence(other, manager.userId()), UUID.randomUUID().toString())) {
      blocked(attach(manager, decision, foreign), "SCOPE_EVIDENCE_NOT_USABLE");
    }
    String file = evidence(id, world.assessor.userId());
    JsonNode supported = ok(attach(manager, decision, file));
    OpenApiSchemas.assertValid("ScopeDecision", supported);
    assertThat(texts(supported.path("evidenceIds"))).containsExactly(file);
    // Who contributed the file does not approve what rests on it.
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(403);
    assertThat(decide(world.assessor2, review, "approve").statusCode()).isEqualTo(200);
    // What is in scope takes no evidence, and neither does what somebody else owns.
    String shop =
        created(scope(manager, id, "shop", "in", "It takes the orders"))
            .path("scopeDecisionId")
            .asString();
    assertThat(attach(manager, shop, file).statusCode()).isEqualTo(409);
    assertThat(attach(manager, UUID.randomUUID().toString(), file).statusCode()).isEqualTo(404);
  }

  @Test
  void anExclusionThatLosesItsEvidenceStopsTheAssessment() {
    shop("database", true);
    toScoping();
    JsonNode wiki = created(scope(manager, id, "wiki", "out", WHY));
    assertThat(decide(world.assessor, wiki.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);
    for (String component : List.of("shop", "orders")) {
      created(scope(manager, id, component, "in", "It handles orders"));
    }
    move(manager, id, "scope_review");
    // A newer file took its place.
    world.replaceEvidence();
    blocked(transition(manager, id, "applicability"), "LIFECYCLE_EXCLUSION_WITHOUT_EVIDENCE");

    // New evidence for an approved exclusion: a second person looks at it again.
    String decision = wiki.path("scopeDecisionId").asString();
    ok(attach(manager, decision, evidence(id, manager.userId())));
    blocked(transition(manager, id, "applicability"), "LIFECYCLE_CHANGES_NOT_CONFIRMED");
    assertThat(decide(world.assessor, open("change_confirmation"), "approve").statusCode())
        .isEqualTo(200);
    move(manager, id, "applicability");
  }

  @Test
  void afterAChangeTheAffectedDecisionsAreConfirmedAgain() {
    shop("database", true);
    toScoping();
    for (String component : List.of("shop", "orders", "wiki")) {
      created(scope(manager, id, component, "in", "It handles orders"));
    }
    move(manager, id, "scope_review", "applicability");
    ok(propose(manager, id, "SDS-1.1", "applicability", "applicable", "It stores the data"));
    JsonNode na = ok(propose(manager, id, "SDS-1.2", "applicability", "not_applicable", WHY));
    assertThat(decide(world.assessor, na.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);

    String next = shop("cloud_resource", true);
    blocked(transition(manager, id, "planning"), "LIFECYCLE_PROFILE_CHANGED");
    JsonNode impact = profile();
    assertThat(texts(impact.path("affectedComponents"))).containsExactly("orders");
    assertThat(
            impact
                .path("affectedScopeDecisions")
                .valueStream()
                .map(d -> d.path("componentRef").asString())
                .toList())
        .containsExactly("orders");
    assertThat(texts(impact.path("affectedRequirements"))).contains("SDS-1.1");

    // Only for the version whose consequences were shown, and only by who confirms profiles.
    assertThat(update(manager, UUID.randomUUID().toString()).statusCode()).isEqualTo(409);
    assertThat(update(world.assessor, next).statusCode()).isEqualTo(403);
    JsonNode updated = ok(update(manager, next));
    assertThat(updated.path("current").asBoolean()).isTrue();
    assertThat(updated.path("architecture").path("architectureVersionId").asString())
        .isEqualTo(next);
    blocked(transition(manager, id, "planning"), "LIFECYCLE_CHANGES_NOT_CONFIRMED");

    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid AND kind ="
                + " 'change_confirmation' AND subject_type = 'scope_decision'",
            id);
    JsonNode shown = ok(world.assessor.browser().get("/api/v1/reviews/" + review));
    assertThat(shown.path("title").asString()).isEqualTo("orders");
    assertThat(shown.toString()).contains("changed_components", "connected_in_scope");
    // Whoever took the change over, or made the decision, does not confirm it.
    assertThat(decide(manager, review, "approve").statusCode()).isEqualTo(403);
    for (String task : open("change_confirmation").split(",")) {
      assertThat(decide(world.assessor2, task, "approve").statusCode()).isEqualTo(200);
    }
    move(manager, id, "planning");
  }

  @Test
  void aChangedFactConcernsWhatItsRulesDecide() {
    shop("database", true);
    created(fact(manager, id, "environment.manages_keys", null, false));
    toScoping();
    created(fact(manager, id, "environment.manages_keys", null, true));
    JsonNode impact = profile();
    assertThat(impact.path("current").asBoolean()).isFalse();
    assertThat(texts(impact.path("changedFacts"))).containsExactly("manages_keys");
    assertThat(texts(impact.path("affectedComponents"))).isEmpty();
    assertThat(texts(impact.path("affectedRequirements"))).isNotEmpty();
    // Saying the same as before ends the difference.
    created(fact(manager, id, "environment.manages_keys", null, false));
    assertThat(profile().path("current").asBoolean()).isTrue();
  }

  @Test
  void whatNoLongerHoldsIsDecidedAgain() {
    shop("database", true);
    toScoping();
    for (String component : List.of("shop", "orders", "wiki")) {
      created(scope(manager, id, component, "in", "It handles orders"));
    }
    ok(update(manager, shop("cloud_resource", true)));
    assertThat(decide(world.assessor, open("change_confirmation"), "reject").statusCode())
        .isEqualTo(200);
    HttpResponse<String> stopped = transition(manager, id, "scope_review");
    blocked(stopped, "LIFECYCLE_CHANGES_NOT_CONFIRMED");
    assertThat(stopped.body()).contains("orders");
    created(scope(manager, id, "orders", "in", "It now runs in the cloud"));
    move(manager, id, "scope_review");
  }

  private void applicability(String excluded) {
    for (String component : List.of("shop", "orders", "wiki")) {
      if (!component.equals(excluded)) {
        created(scope(manager, id, component, "in", "It handles orders"));
      }
    }
    move(manager, id, "scope_review", "applicability");
  }

  private String task(String kind, String subject) {
    return Fixtures.text(
        "SELECT max(id::text) FROM psc.review_task WHERE assessment_id = ?::uuid AND kind = ?"
            + " AND subject_ref = ? AND status IN ('open', 'assigned')",
        id,
        kind,
        subject);
  }

  @Test
  void aConclusionNobodyAcceptedIsAlsoConfirmedAgain() {
    shop("database", true);
    toScoping();
    applicability(null);
    ok(propose(manager, id, "SDS-1.1", "applicability", "applicable", "It stores the data"));
    ok(propose(world.assessor, id, "SDS-1.1", "finding", "missing_evidence", "Nothing yet"));
    ok(update(manager, shop("cloud_resource", true)));
    String question = task("change_confirmation", "SDS-1.1");
    assertThat(question).isNotNull();
    assertThat(decide(world.assessor, question, "approve").statusCode()).isEqualTo(403);
    // A new conclusion answers the question, too.
    ok(propose(world.assessor, id, "SDS-1.1", "finding", "insufficient_evidence", "Too old"));
    assertThat(task("change_confirmation", "SDS-1.1")).isNull();
  }

  @Test
  void aRefusedExclusionStaysRefused() {
    shop("database", true);
    toScoping();
    JsonNode wiki = created(scope(manager, id, "wiki", "out", WHY));
    String decision = wiki.path("scopeDecisionId").asString();
    assertThat(decide(world.assessor, wiki.path("reviewId").asString(), "approve").statusCode())
        .isEqualTo(200);
    String attached =
        ok(manager.browser().get("/api/v1/assessments/" + id + "/scope-decisions"))
            .get(0)
            .path("evidenceIds")
            .get(0)
            .asString();
    // The same file again is nothing new to ask about.
    ok(attach(manager, decision, attached));
    assertThat(open("change_confirmation")).isNull();

    // Two causes before anybody answered: the reviewer sees both, and who asked does not answer.
    ok(update(world.owner, moved()));
    ok(attach(manager, decision, evidence(id, manager.userId())));
    String question = task("change_confirmation", decision);
    assertThat(ok(world.assessor.browser().get("/api/v1/reviews/" + question)).toString())
        .contains("changed_components", "changed_evidence");
    assertThat(
            Fixtures.text("SELECT payload::text FROM psc.review_task WHERE id = ?::uuid", question))
        .contains(world.owner.userId().toString(), manager.userId().toString());
    ok(decide(world.assessor, question, "reject"));
    HttpResponse<String> late = attach(manager, decision, evidence(id, manager.userId()));
    assertThat(late.statusCode()).as(late.body()).isEqualTo(409);
    assertThat(late.body()).contains("SCOPE_EXCLUSION_REFUSED");
    ok(update(manager, shop("database", true)));
    assertThat(task("change_confirmation", decision)).isNull();
    blocked(transition(manager, id, "scope_review"), "LIFECYCLE_CHANGES_NOT_CONFIRMED");
  }

  @Test
  void onlyANewDecisionOfTheSameThingSettlesTheQuestion() {
    shop("database", true);
    toScoping();
    applicability(null);
    ok(propose(manager, id, "SDS-1.1", "applicability", "applicable", "It stores the data"));
    ok(propose(world.assessor, id, "SDS-1.1", "finding", "missing_evidence", "Nothing yet"));
    JsonNode na = ok(propose(manager, id, "SDS-1.2", "applicability", "not_applicable", WHY));
    String waiting = na.path("reviewId").asString();
    String seen = AssessmentWorld.task(world.assessor, waiting).path("etag").asString();

    // Nothing says that SDS-1.2 is about this kind, but it was left out for want of something.
    ok(update(manager, added("hsm", "vault")));
    String leftOut = task("change_confirmation", "SDS-1.2");
    final String concluded = task("change_confirmation", "SDS-1.1");
    assertThat(leftOut).isNotNull();
    assertThat(concluded).isNotNull();
    // Who had the approval open before the change looks at it again; it settles nothing.
    assertThat(AssessmentWorld.task(world.assessor, waiting).path("etag").asString())
        .isNotEqualTo(seen);
    ok(decide(world.assessor, waiting, "approve"));
    assertThat(task("change_confirmation", "SDS-1.2")).isEqualTo(leftOut);
    propose(manager, id, "SDS-1.2", "finding", "assessment_in_progress", "Looking again");
    assertThat(task("change_confirmation", "SDS-1.2")).isEqualTo(leftOut);
    ok(propose(manager, id, "SDS-1.1", "applicability", "conditionally_applicable", "In part"));
    assertThat(task("change_confirmation", "SDS-1.1")).isEqualTo(concluded);

    // Accepting is no way around the question, nor around a "no". (A failed control needs more
    // steps than matter here.)
    Fixtures.exec("ALTER TABLE psc.requirement_status DISABLE TRIGGER USER");
    Fixtures.exec(
        "UPDATE psc.requirement_status SET finding = 'not_satisfied'"
            + " WHERE tenant_id = ? AND requirement_id = 'SDS-1.1'",
        world.tenant.id());
    Fixtures.exec("ALTER TABLE psc.requirement_status ENABLE TRIGGER USER");
    HttpResponse<String> early = AssessmentWorld.accept(world.assessor2, id, "SDS-1.1");
    assertThat(early.statusCode()).as(early.body()).isEqualTo(409);
    assertThat(early.body()).contains("CHANGE_NOT_CONFIRMED");
    ok(decide(world.assessor2, concluded, "reject"));
    assertThat(AssessmentWorld.accept(world.assessor2, id, "SDS-1.1").body())
        .contains("CHANGE_NOT_CONFIRMED");
    ok(propose(world.assessor, id, "SDS-1.1", "finding", "insufficient_evidence", "Too old"));
    assertThat(AssessmentWorld.accept(world.assessor2, id, "SDS-1.1").body())
        .contains("NOT_CONCLUDED");
  }

  @Test
  void whoOfferedSharedEvidenceDoesNotApproveWhatRestsOnIt() {
    shop("database", true);
    toScoping();
    JsonNode wiki = created(scope(manager, id, "wiki", "out", WHY));
    Fixtures.exec("ALTER TABLE psc.evidence_share DISABLE TRIGGER ALL");
    Fixtures.exec(
        "INSERT INTO psc.evidence_share (id, tenant_id, version_id, evidence_version_id,"
            + " offered_by, evidence_id, source_assessment_id, assessment_id, definition_id,"
            + " requirement_ids, library_version_id, control_ids)"
            + " SELECT gen_random_uuid(), x.tenant_id, x.version_id, x.evidence_version_id, ?,"
            + " gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 'D', ARRAY['SDS-1.1'],"
            + " gen_random_uuid(), ARRAY['C'] FROM psc.scope_decision_evidence x"
            + " WHERE x.scope_decision_id = ?::uuid",
        world.assessor.userId(),
        wiki.path("scopeDecisionId").asString());
    Fixtures.exec("ALTER TABLE psc.evidence_share ENABLE TRIGGER ALL");
    String review = wiki.path("reviewId").asString();
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(403);
    assertThat(decide(world.assessor2, review, "approve").statusCode()).isEqualTo(200);
  }

  /** The shop with one more component. */
  private String added(String type, String name) {
    Map<String, Object> body = new LinkedHashMap<>();
    JsonNode versions =
        ok(
            manager
                .browser()
                .get("/api/v1/environments/" + world.environmentId + "/architecture-versions"));
    body.put("basedOn", versions.get(0).path("architectureVersionId").asString());
    body.put(
        "elements",
        List.of(
            element(1, "application", "shop"),
            element(2, "database", "orders"),
            element(3, "service", "wiki"),
            element(4, type, name)));
    body.put("relationships", List.of());
    body.put("dataFlows", List.of());
    body.put("trustBoundaries", List.of());
    return world.saveArchitecture(body, true);
  }

  /** The wiki is a database by now. */
  private String moved() {
    Map<String, Object> body = new LinkedHashMap<>();
    JsonNode versions =
        ok(
            manager
                .browser()
                .get("/api/v1/environments/" + world.environmentId + "/architecture-versions"));
    body.put("basedOn", versions.get(0).path("architectureVersionId").asString());
    body.put(
        "elements",
        List.of(
            element(1, "application", "shop"),
            element(2, "database", "orders"),
            element(3, "database", "wiki")));
    body.put("relationships", List.of());
    body.put("dataFlows", List.of());
    body.put("trustBoundaries", List.of());
    return world.saveArchitecture(body, true);
  }

  @Test
  void anApprovalIsAboutWhatTheReviewerSaw() {
    shop("database", true);
    toScoping();
    JsonNode wiki = created(scope(manager, id, "wiki", "out", WHY));
    String review = wiki.path("reviewId").asString();
    String seen = AssessmentWorld.task(world.assessor, review).path("etag").asString();
    ok(attach(manager, wiki.path("scopeDecisionId").asString(), evidence(id, manager.userId())));
    String now = AssessmentWorld.task(world.assessor, review).path("etag").asString();
    assertThat(now).isNotEqualTo(seen);
    ok(update(manager, shop("cloud_resource", true)));
    assertThat(AssessmentWorld.task(world.assessor, review).path("etag").asString())
        .isNotEqualTo(now);
  }

  @Test
  void whoDrewOrConfirmedTheArchitectureDoesNotApproveWhatRestsOnIt() {
    shop("database", true);
    toScoping();
    String review = created(scope(manager, id, "wiki", "out", WHY)).path("reviewId").asString();
    // The assessor saved the version the assessment rests on.
    Fixtures.exec("ALTER TABLE psc.architecture_version DISABLE TRIGGER USER");
    Fixtures.exec(
        "UPDATE psc.architecture_version SET created_by = ? WHERE tenant_id = ?",
        world.assessor.userId(),
        world.tenant.id());
    Fixtures.exec("ALTER TABLE psc.architecture_version ENABLE TRIGGER USER");
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(403);
    assertThat(decide(world.assessor2, review, "approve").statusCode()).isEqualTo(200);
  }

  @Test
  void factsThatSpeakAgainstAnExclusionStopTheAssessment() {
    shop("database", true);
    toScoping();
    String review = created(scope(manager, id, "wiki", "out", WHY)).path("reviewId").asString();
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(200);
    for (String component : List.of("shop", "orders")) {
      created(scope(manager, id, component, "in", "It handles orders"));
    }
    move(manager, id, "scope_review");
    created(fact(manager, id, "component.stores_demo_data", "wiki", true));
    blocked(transition(manager, id, "applicability"), "LIFECYCLE_FACTS_CHANGED");
  }

  @Test
  void anAssessmentFromBeforeThereWereProfilesGetsOne() {
    shop("database", true);
    toScoping();
    String review = created(scope(manager, id, "wiki", "out", WHY)).path("reviewId").asString();
    assertThat(decide(world.assessor, review, "approve").statusCode()).isEqualTo(200);
    Fixtures.exec("ALTER TABLE psc.assessment_profile DISABLE TRIGGER USER");
    Fixtures.exec("DELETE FROM psc.assessment_profile WHERE tenant_id = ?", world.tenant.id());
    Fixtures.exec("ALTER TABLE psc.assessment_profile ENABLE TRIGGER USER");
    blocked(transition(manager, id, "scope_review"), "LIFECYCLE_PROFILE_MISSING");
    world.updateProfile(id);
    // What was left out before is looked at again on the first architecture.
    blocked(transition(manager, id, "scope_review"), "LIFECYCLE_CHANGES_NOT_CONFIRMED");
    assertThat(decide(world.assessor2, open("change_confirmation"), "approve").statusCode())
        .isEqualTo(200);
    move(manager, id, "scope_review");
  }

  @Test
  void whoMayNotReadTheArchitectureDoesNotLearnFromItHere() {
    shop("database", true);
    toScoping();
    created(scope(manager, id, "shop", "in", "It takes the orders"));
    created(scope(manager, id, "orders", "in", "It keeps the orders"));
    String path = "/api/v1/assessments/" + id;
    assertThat(world.admin.browser().get(path + "/profile").statusCode()).isEqualTo(403);
    JsonNode shown = ok(world.admin.browser().get(path + "/scope-decisions"));
    assertThat(shown.get(0).path("connectedInScope")).isEmpty();
    assertThat(shown.get(0).path("dataTypes")).isEmpty();
    // How many components are left, but not which.
    move(manager, id, "scope_review");
    String progress = world.admin.browser().get(path + "/progress").body();
    assertThat(progress).contains("1 component(s)").doesNotContain("wiki");
  }

  @Test
  void anotherCompanyFindsNothing() throws Exception {
    AssessmentWorld other = new AssessmentWorld(port, artifacts.resolve("o"), "sds-1");
    String path = "/api/v1/assessments/" + id + "/profile";
    assertThat(other.manager.browser().get(path).statusCode()).isEqualTo(404);
    assertThat(update(other.manager, UUID.randomUUID().toString()).statusCode()).isEqualTo(404);
    assertThat(
            attach(other.manager, UUID.randomUUID().toString(), UUID.randomUUID().toString())
                .statusCode())
        .isEqualTo(404);
    assertThat(Json.read(manager.browser().get(path).body()).isObject()).isTrue();
  }
}
