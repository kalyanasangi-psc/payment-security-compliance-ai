package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.complete;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.propose;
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
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The evidence plan (V44, FR-EVP-01/02, FR-COV-03): nothing the pinned catalogue asks for is left
 * out, and the plan follows applicability. Synthetic data only.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class EvidencePlanTest extends IntegrationTest {

  private static final String REASON =
      "The component handles marketing content only and is outside the documented boundary.";
  private static final String CARD = "4111 1111 1111 1111"; // invented test number

  /** No definition names it. */
  private static final String BARE = "SDS-1.1.b";

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String id;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1", EvidencePlanTest::withGaps);
    id = world.createAssessment(world.manager);
  }

  /**
   * A second procedure of SDS-1.1 without any evidence, and a definition that names only the
   * requirement SDS-1.2.
   */
  private static PackContent withGaps(PackContent pack) {
    PackContent more =
        PackFixtures.edit(
            PackFixtures.firstChapter(pack),
            "catalogue.json",
            c -> {
              for (JsonNode r : c.path("requirements")) {
                if ("SDS-1.1".equals(r.path("requirementId").asString())) {
                  ArrayNode procedures = (ArrayNode) r.path("testingProcedures");
                  ObjectNode copy = (ObjectNode) procedures.get(0).deepCopy();
                  procedures.add(copy.put("procedureId", BARE));
                }
              }
              return c;
            });
    return PackFixtures.edit(
        more,
        "evidence-definitions.json",
        d -> {
          ArrayNode definitions = (ArrayNode) d.path("definitions");
          ObjectNode copy = (ObjectNode) definitions.get(1).deepCopy();
          copy.remove(List.of("factKey", "questions", "collectorMappings"));
          copy.put("definitionId", "SDS-EV-GENERAL");
          ((ArrayNode) copy.path("testingProcedureIds")).removeAll();
          ((ArrayNode) copy.path("targetComponentTypes")).removeAll();
          definitions.add(copy);
          return d;
        });
  }

  // ---------- Steps ----------

  private void toApplicability() {
    move(world.manager, id, "discovery", "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND status = 'open' AND kind = 'profile_confirmation'",
            id);
    ok(decide(world.owner, profile, "approve"));
    move(world.manager, id, "scoping");
    created(scope(world.manager, id, "payment-api", "in", "It stores the demo data"));
    move(world.manager, id, "scope_review", "applicability");
  }

  private void toPlanning() {
    toApplicability();
    for (String requirement : List.of("SDS-1.1", "SDS-1.2")) {
      applicability(requirement, "applicable");
    }
    move(world.manager, id, "planning");
  }

  private JsonNode applicability(String requirement, String value) {
    return ok(propose(world.manager, id, requirement, "applicability", value, REASON));
  }

  /**
   * A granted "not applicable" holds for its version today (G7): a new version starts without it
   * and gets a plan of its own. So the value is changed past the guard, and the change of another
   * requirement brings the plan in line.
   */
  private void appliesAgain(String requirement) {
    refused(
        propose(world.manager, id, requirement, "applicability", "undetermined", REASON),
        422,
        "GUARDRAIL_G7_APPROVAL_IN_FORCE");
    Fixtures.exec(
        "UPDATE psc.requirement_status SET applicability = 'undetermined'"
            + " WHERE tenant_id = ? AND requirement_id = ?",
        world.tenant.id(),
        requirement);
    applicability("SDS-1.1", "conditionally_applicable");
  }

  private JsonNode page(Actor by, String query) {
    JsonNode page = ok(by.browser().get("/api/v1/assessments/" + id + "/evidence-plan" + query));
    OpenApiSchemas.assertValidResponse("listEvidencePlan", "200", page);
    return page;
  }

  private List<JsonNode> entries(String query) {
    return page(world.manager, query).path("items").valueStream().toList();
  }

  private JsonNode entry(String procedure) {
    return entries("").stream()
        .filter(e -> procedure.equals(e.path("procedureId").asString(null)))
        .findFirst()
        .orElseThrow();
  }

  private static List<String> keys(List<JsonNode> entries) {
    return entries.stream()
        .map(e ->
            e.path("requirementId").asString()
                + "/"
                + e.path("procedureId").asString("-")
                + "/"
                + e.path("definitionId").asString("-"))
        .toList();
  }

  private static Set<String> states(List<JsonNode> entries) {
    Set<String> states = new TreeSet<>();
    entries.forEach(e -> states.add(e.path("state").asString()));
    return states;
  }

  private HttpResponse<String> assign(
      Actor by, String entry, Map<String, Object> body, String etag, UUID key) {
    return by.browser()
        .post(
            "/api/v1/evidence-plan-entries/" + entry + "/assignment",
            Passkey.json().writeValueAsString(body),
            key,
            Map.of("If-Match", etag));
  }

  private HttpResponse<String> assign(Actor by, JsonNode entry, Map<String, Object> body) {
    return assign(
        by,
        entry.path("evidencePlanEntryId").asString(),
        body,
        entry.path("etag").asString(),
        UUID.randomUUID());
  }

  /** As an administrator of the database, past every trigger, for one session only. */
  private void past(String... statements) {
    try (Connection c = Fixtures.superuser()) {
      c.createStatement().execute("SET session_replication_role = replica");
      for (String sql : statements) {
        c.createStatement()
            .execute(
                sql.replace(
                    "{v}",
                    "version_id IN (SELECT id FROM psc.assessment_version WHERE assessment_id = '"
                        + id
                        + "')"));
      }
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The assessment as it was before there were plans. */
  private void forgetThePlan() {
    past(
        "DELETE FROM psc.evidence_plan_entry WHERE {v}", "DELETE FROM psc.evidence_plan WHERE {v}");
    assertThat(page(world.manager, "").path("planned").asBoolean()).isFalse();
  }

  private String stored() {
    return Fixtures.text(
        "SELECT coalesce(string_agg(to_jsonb(e)::text, '|' ORDER BY e.id), '') FROM"
            + " psc.evidence_plan_entry e WHERE e.tenant_id = ?",
        world.tenant.id());
  }

  private long audited(String action) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action = ?",
        world.tenant.id(),
        action);
  }

  private static void refused(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.body()).contains(code);
    OpenApiSchemas.assertValid("Problem", Json.read(response.body()));
  }

  private void incomplete(HttpResponse<String> response, String... named) {
    refused(response, 422, "LIFECYCLE_EVIDENCE_PLAN_INCOMPLETE");
    assertThat(response.body()).contains(named);
  }

  // ---------- What the plan holds ----------

  @Test
  void everyRequirementAndProcedureOfTheCatalogueIsPlanned() {
    toApplicability();
    applicability("SDS-1.1", "applicable");
    applicability("SDS-1.2", "conditionally_applicable");
    assertThat(page(world.manager, "").path("planned").asBoolean()).isFalse();
    move(world.manager, id, "planning");

    List<JsonNode> all = entries("");
    assertThat(page(world.manager, "").path("planned").asBoolean()).isTrue();
    assertThat(keys(all))
        .containsExactly(
            "SDS-1.1/SDS-1.1.a/SDS-EV-ENC",
            "SDS-1.1/" + BARE + "/-",
            "SDS-1.2/SDS-1.2.a/SDS-EV-KEYREV",
            "SDS-1.2/-/SDS-EV-GENERAL");
    // Compared with the catalogue itself, not with a list of this test.
    Set<String> procedures = new TreeSet<>();
    Set<String> requirements = new TreeSet<>();
    for (JsonNode r : world.pack.files().get("catalogue.json").path("requirements")) {
      if (r.path("assessable").asBoolean(true)) {
        requirements.add(r.path("requirementId").asString());
        r.path("testingProcedures").forEach(p -> procedures.add(p.path("procedureId").asString()));
      }
    }
    assertThat(all.stream().map(e -> e.path("requirementId").asString())).containsAll(requirements);
    assertThat(all.stream().map(e -> e.path("procedureId").asString(null))).containsAll(procedures);

    JsonNode known = entry("SDS-1.2.a");
    assertThat(known.path("standard").asString()).isNotBlank();
    assertThat(known.path("evidenceType").asString()).isEqualTo("procedure");
    assertThat(known.path("sources").toString()).isEqualTo("[\"manual_export\"]");
    assertThat(known.path("targetComponentTypes").toString()).isEqualTo("[\"key_management\"]");
    // Both ways the pack permits are kept.
    assertThat(known.path("methods").toString()).isEqualTo("[\"manual_upload\",\"interview\"]");
    assertThat(known.path("frequency").asString()).isEqualTo("annual");
    assertThat(known.path("coverage").asString()).isEqualTo("per_environment");
    assertThat(known.path("validityDays").asInt()).isEqualTo(365);
    assertThat(known.path("reviewRequired").asBoolean()).isTrue();
    assertThat(known.path("reviewerRole").asString()).isEqualTo("internal_assessor");
    assertThat(known.path("unknown").toString()).isEqualTo("[\"owner\"]");

    JsonNode bare = entry(BARE);
    assertThat(bare.path("unknown").valueStream().map(JsonNode::asString))
        .containsExactly(
            "evidence_type",
            "source",
            "target_component",
            "owner",
            "method",
            "frequency",
            "coverage",
            "validity",
            "review_need");
    assertThat(all.get(3).path("unknown").valueStream().map(JsonNode::asString))
        .containsExactly("procedure", "target_component", "owner");
  }

  @Test
  void thePlanIsFilteredAndPaged() {
    toPlanning();
    assertThat(keys(entries("?requirementId=SDS-1.2"))).hasSize(2).allMatch(k -> k.contains("1.2"));
    assertThat(entries("?requirementId=SDS-9")).isEmpty();
    assertThat(entries("?state=planned")).hasSize(4);
    assertThat(entries("?state=cancelled")).isEmpty();
    List<JsonNode> paged = new ArrayList<>();
    String cursor = "";
    do {
      JsonNode page = page(world.manager, "?limit=3" + cursor);
      page.path("items").forEach(paged::add);
      String next = page.path("nextCursor").asString(null);
      cursor = next == null ? null : "&cursor=" + next;
    } while (cursor != null);
    assertThat(keys(paged)).isEqualTo(keys(entries("")));
    String path = "/api/v1/assessments/" + id + "/evidence-plan";
    for (String bad :
        List.of("?state=x", "?limit=0", "?cursor=x", "?cursor=MXx4", "?cursor=eHx5fHo")) {
      assertThat(world.manager.browser().get(path + bad).statusCode()).as(bad).isEqualTo(400);
    }
  }

  // ---------- Following applicability ----------

  @Test
  void anApprovedNotApplicableCancelsAndALaterChangeRestores() {
    toPlanning();
    ok(assign(world.manager, entry("SDS-1.2.a"), Map.of("targetComponent", "key-store")));
    String review = applicability("SDS-1.2", "not_applicable").path("reviewId").asString();
    // While the approval is pending nothing is skipped.
    assertThat(states(entries(""))).containsExactly("planned");
    ok(decide(world.assessor, review, "approve"));
    assertThat(states(entries("?requirementId=SDS-1.2"))).containsExactly("cancelled");
    assertThat(states(entries("?requirementId=SDS-1.1"))).containsExactly("planned");
    assertThat(
            Fixtures.text(
                "SELECT details::text FROM psc.audit_event WHERE tenant_id = ?"
                    + " AND action = 'reconcileEvidencePlan' ORDER BY seq DESC LIMIT 1",
                world.tenant.id()))
        .contains("\"cancelled\": \"SDS-1.2\"");
    refused(
        assign(world.manager, entry("SDS-1.2.a"), Map.of("targetComponent", "other")),
        409,
        "PLAN_ENTRY_CANCELLED");
    // A cancelled entry is no gap.
    world.askForEvidence(id, "SDS-EV-ENC");
    move(world.manager, id, "collection");

    appliesAgain("SDS-1.2");
    assertThat(states(entries(""))).containsExactly("planned");
    assertThat(entries("")).hasSize(4);
    assertThat(entry("SDS-1.2.a").path("targetComponent").asString()).isEqualTo("key-store");
  }

  /** The way people take: what was approved stays in its version, and the next one decides anew. */
  @Test
  void aNewVersionPlansAgainWhatDidNotApply() {
    toPlanning();
    String review = applicability("SDS-1.2", "not_applicable").path("reviewId").asString();
    ok(decide(world.assessor, review, "approve"));
    assertThat(states(entries("?requirementId=SDS-1.2"))).containsExactly("cancelled");
    HttpResponse<String> asked =
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + id + "/versions",
                "{\"reason\":\"The keys are managed here after all\"}");
    assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
    ok(decide(world.manager2, Json.read(asked.body()).path("reviewId").asString(), "approve"));
    assertThat(page(world.manager, "").path("planned").asBoolean()).isFalse();
    toPlanning();
    assertThat(entries("")).hasSize(4);
    assertThat(states(entries(""))).containsExactly("planned");
    // What was approved is still what the earlier version holds.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_plan_entry e JOIN psc.assessment_version v"
                    + " ON v.id = e.version_id WHERE e.tenant_id = ? AND v.version_no = 1"
                    + " AND e.requirement_id = 'SDS-1.2' AND e.state = 'cancelled'",
                world.tenant.id()))
        .isEqualTo(2);
  }

  @Test
  void aRejectedNotApplicableChangesNothing() {
    toPlanning();
    String before = stored();
    String review = applicability("SDS-1.2", "not_applicable").path("reviewId").asString();
    ok(decide(world.assessor, review, "reject"));
    assertThat(stored()).isEqualTo(before);
  }

  @Test
  void whatDidNotApplyWhenThePlanningBeganIsPlannedOnceItDoes() {
    toApplicability();
    applicability("SDS-1.1", "applicable");
    String review = applicability("SDS-1.2", "not_applicable").path("reviewId").asString();
    ok(decide(world.assessor, review, "approve"));
    move(world.manager, id, "planning");
    assertThat(keys(entries(""))).hasSize(2).allMatch(k -> k.startsWith("SDS-1.1/"));
    world.askForEvidence(id, "SDS-EV-ENC");
    move(world.manager, id, "collection");
    appliesAgain("SDS-1.2");
    assertThat(entries("")).hasSize(4);
    assertThat(states(entries(""))).containsExactly("planned");
  }

  @Test
  void doingItAgainChangesNothing() {
    toPlanning();
    String before = stored();
    long audited = audited("reconcileEvidencePlan");
    applicability("SDS-1.2", "conditionally_applicable");
    Fixtures.exec(
        "UPDATE psc.assessment_version SET lifecycle_state = 'applicability'"
            + " WHERE assessment_id = ?::uuid",
        id);
    move(world.manager, id, "planning");
    assertThat(stored()).isEqualTo(before);
    assertThat(audited("reconcileEvidencePlan")).isEqualTo(audited);
  }

  // ---------- Nothing is left out (FR-COV-03) ----------

  @Test
  void aMissingEntryBlocksTheCollection() {
    toPlanning();
    world.askForEvidence(id, "SDS-EV-ENC");
    past("DELETE FROM psc.evidence_plan_entry WHERE {v} AND procedure_id = '" + BARE + "'");
    incomplete(transition(world.manager, id, "collection"), BARE);
    // The page says so before anybody tries, and trying again repairs nothing in silence.
    assertThat(world.manager.browser().get("/api/v1/assessments/" + id + "/progress").body())
        .contains("LIFECYCLE_EVIDENCE_PLAN_INCOMPLETE");
    incomplete(transition(world.manager, id, "collection"), BARE);
    // The next change of an applicability brings the plan in line again.
    applicability("SDS-1.2", "conditionally_applicable");
    move(world.manager, id, "collection");
    assertThat(entries("")).hasSize(4);
    assertThat(
            Fixtures.text(
                "SELECT details ->> 'addedFor' FROM psc.audit_event WHERE tenant_id = ?"
                    + " AND action = 'reconcileEvidencePlan' ORDER BY seq DESC LIMIT 1",
                world.tenant.id()))
        .isEqualTo(BARE);
  }

  @Test
  void anEntryThatSaysSomethingElseThanThePackBlocks() {
    toPlanning();
    world.askForEvidence(id, "SDS-EV-ENC");
    past(
        "UPDATE psc.evidence_plan_entry SET methods = '{interview}' WHERE {v}"
            + " AND procedure_id = 'SDS-1.1.a'");
    incomplete(transition(world.manager, id, "collection"), "SDS-1.1.a");
    past(
        "DELETE FROM psc.evidence_plan_entry WHERE {v} AND procedure_id = 'SDS-1.1.a'",
        "UPDATE psc.evidence_plan_entry SET definition_id = 'INVENTED' WHERE {v}"
            + " AND definition_id = 'SDS-EV-GENERAL'");
    applicability("SDS-1.2", "conditionally_applicable");
    incomplete(transition(world.manager, id, "collection"), "SDS-1.2");
  }

  /** Members limited to single assessments do not read the plan. */
  @Test
  void whoSeesSingleAssessmentsOnlyDoesNotReadThePlan() {
    toPlanning();
    Actor guest = world.actor("external_assessor");
    Fixtures.exec(
        "UPDATE psc.membership SET kind = 'external_assessor', valid_to = now() + interval '1 day',"
            + " scope = jsonb_build_object('type', 'assessments',"
            + " 'assessmentIds', jsonb_build_array(?::text)) WHERE user_id = ?",
        id,
        guest.userId());
    assertThat(guest.browser().get("/api/v1/assessments/" + id + "/evidence-plan").statusCode())
        .isEqualTo(403);
  }

  @Test
  void anEntryCancelledWithoutApprovalBlocksToo() {
    toPlanning();
    world.askForEvidence(id, "SDS-EV-ENC");
    past(
        "UPDATE psc.evidence_plan_entry SET state = 'cancelled' WHERE {v}"
            + " AND definition_id = 'SDS-EV-GENERAL'");
    incomplete(transition(world.manager, id, "collection"), "SDS-1.2");
  }

  /** FR-COV-03: a requirement whose record is gone is an error, not one requirement less. */
  @Test
  void aRequirementWithoutARecordBlocks() {
    toPlanning();
    world.askForEvidence(id, "SDS-EV-ENC");
    past(
        "DELETE FROM psc.evidence_plan_entry WHERE {v} AND requirement_id = 'SDS-1.2'",
        "DELETE FROM psc.requirement_status WHERE {v} AND requirement_id = 'SDS-1.2'");
    incomplete(transition(world.manager, id, "collection"), "SDS-1.2.a");
  }

  @Test
  void aMissingEntryBlocksTheCompletion() {
    id = world.readySds1();
    past("DELETE FROM psc.evidence_plan_entry WHERE {v} AND procedure_id = '" + BARE + "'");
    incomplete(complete(world.manager, id), BARE);
    assertThat(
            ok(world.manager.browser().get("/api/v1/assessments/" + id))
                .path("lifecycleState")
                .asString())
        .isEqualTo("final_review");
  }

  // ---------- Assessments from before the plans ----------

  @Test
  void anEarlierAssessmentGetsItsPlanWithTheNextStep() {
    toPlanning();
    world.askForEvidence(id, "SDS-EV-ENC");
    world.askForEvidence(id, "SDS-EV-KEYREV");
    forgetThePlan();
    assertThat(world.manager.browser().get("/api/v1/assessments/" + id + "/progress").body())
        .doesNotContain("LIFECYCLE_EVIDENCE_PLAN_INCOMPLETE");
    move(world.manager, id, "collection");
    assertThat(entries("")).hasSize(4);
    forgetThePlan();
    move(world.manager, id, "validation");
    assertThat(entries("")).hasSize(4);
    assertThat(page(world.manager, "").path("planned").asBoolean()).isTrue();
  }

  @Test
  void anEarlierAssessmentGetsItsPlanWithTheCompletion() {
    id = world.readySds1();
    forgetThePlan();
    assertThat(complete(world.manager, id).statusCode()).isEqualTo(200);
    // SDS-1.2 was approved as not applicable before.
    assertThat(keys(entries(""))).hasSize(2).allMatch(k -> k.startsWith("SDS-1.1/"));
  }

  @Test
  void anEarlierAssessmentGetsItsPlanWithARequestOrANewApplicability() {
    toPlanning();
    forgetThePlan();
    world.askForEvidence(id, "SDS-EV-ENC");
    assertThat(entries("")).hasSize(4);
    forgetThePlan();
    String review = applicability("SDS-1.2", "not_applicable").path("reviewId").asString();
    assertThat(states(entries(""))).containsExactly("planned");
    forgetThePlan();
    ok(decide(world.assessor, review, "approve"));
    assertThat(states(entries("?requirementId=SDS-1.1"))).containsExactly("planned");
    assertThat(states(entries("?requirementId=SDS-1.2"))).containsExactly("cancelled");
  }

  @Test
  void twoChangesAtOnceMakeOneCompletePlan() {
    toPlanning();
    for (int round = 0; round < 3; round++) {
      forgetThePlan();
      String value = round % 2 == 0 ? "conditionally_applicable" : "applicable";
      var both =
          List.of("SDS-1.1", "SDS-1.2").stream()
              .map(r ->
                  CompletableFuture.supplyAsync(
                      () -> propose(world.manager, id, r, "applicability", value, REASON)))
              .toList();
      both.forEach(f -> ok(f.join()));
      assertThat(entries("")).hasSize(4);
      assertThat(states(entries(""))).containsExactly("planned");
    }
  }

  // ---------- Who and which component ----------

  @Test
  void aPersonSaysWhoAndWhichComponent() {
    toPlanning();
    JsonNode before = entry(BARE);
    Actor contributor = world.actor("evidence_contributor");
    Actor admin = world.actor("org_admin");
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("ownerUserId", contributor.userId().toString());
    body.put("targetComponent", "Payment-API");
    UUID key = UUID.randomUUID();
    String entryId = before.path("evidencePlanEntryId").asString();
    String etag = before.path("etag").asString();
    HttpResponse<String> first = assign(admin, entryId, body, etag, key);
    JsonNode after = ok(first);
    OpenApiSchemas.assertValidResponse("assignEvidencePlanEntry", "200", after);
    assertThat(after.path("ownerUserId").asString()).isEqualTo(contributor.userId().toString());
    assertThat(after.path("targetComponent").asString()).isEqualTo("Payment-API");
    assertThat(after.path("unknown").toString()).doesNotContain("owner", "target_component");
    assertThat(after.path("etag").asString()).isNotEqualTo(etag);
    assertThat(entry(BARE)).isEqualTo(after);
    // Sent twice, it happens once.
    assertThat(ok(assign(admin, entryId, body, etag, key))).isEqualTo(after);
    assertThat(audited("assignEvidencePlanEntry")).isEqualTo(1);
    refused(assign(admin, entryId, body, etag, UUID.randomUUID()), 412, "PRECONDITION_FAILED");

    // The same component is one thing, whatever the capitals; the owner stays.
    ok(assign(world.manager, entry("SDS-1.1.a"), Map.of("targetComponent", "payment-api")));
    assertThat(entry("SDS-1.1.a").path("targetComponent").asString()).isEqualTo("Payment-API");
    ok(assign(world.manager, entry(BARE), Map.of("targetComponent", "database")));
    assertThat(entry(BARE).path("ownerUserId").asString())
        .isEqualTo(contributor.userId().toString());
    // Who only contributes sees what is theirs.
    assertThat(keys(page(contributor, "").path("items").valueStream().toList()))
        .containsExactly("SDS-1.1/" + BARE + "/-");

    // An owner who left delivers nothing any more, so the owner counts as unknown.
    Fixtures.exec(
        "UPDATE psc.membership SET valid_to = now() WHERE user_id = ?", contributor.userId());
    assertThat(entry(BARE).path("unknown").toString()).contains("owner");
    // Who no longer sees the product gets no answer either, not even to what was asked before.
    Fixtures.scopeToProducts(admin.userId(), UUID.randomUUID().toString());
    assertThat(assign(admin, entryId, body, etag, key).statusCode()).isEqualTo(404);
  }

  @Test
  void onlySomeMayAssignAndOnlyToSomebodyWhoMayDeliver() throws Exception {
    toPlanning();
    JsonNode entry = entry(BARE);
    for (String role :
        List.of("product_owner", "internal_assessor", "evidence_contributor", "readonly_auditor")) {
      assertThat(
              assign(world.actor(role), entry, Map.of("targetComponent", "database")).statusCode())
          .as(role)
          .isEqualTo(403);
    }
    Actor auditor = world.actor("readonly_auditor");
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    for (Actor nobody : List.of(auditor, other.manager)) {
      refused(
          assign(world.manager, entry, Map.of("ownerUserId", nobody.userId().toString())),
          422,
          "OWNER_NOT_ELIGIBLE");
    }
    refused(assign(world.manager, entry, Map.of()), 400, "INVALID_REQUEST");
    assertThat(entry(BARE)).isEqualTo(entry);
  }

  @Test
  void aNameWithProhibitedDataIsRefusedAndNotStored() {
    toPlanning();
    JsonNode entry = entry(BARE);
    for (String bad :
        List.of(CARD, "db " + CARD.replace(" ", ""), "db " + CARD.replace(' ', '-'))) {
      HttpResponse<String> response = assign(world.manager, entry, Map.of("targetComponent", bad));
      assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
      assertThat(response.body()).doesNotContain("1111");
    }
    for (String bad : List.of("arn:aws:s3:::x", "<b>", " db", "a\nb", "")) {
      refused(assign(world.manager, entry, Map.of("targetComponent", bad)), 400, "INVALID_REQUEST");
    }
    assertThat(entry(BARE)).isEqualTo(entry);
    for (String table : List.of("audit_event", "idempotency_key", "evidence_plan_entry")) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc."
                      + table
                      + " t WHERE tenant_id = ? AND to_jsonb(t)::text ~ '4111.?1111'",
                  world.tenant.id()))
          .as(table)
          .isZero();
    }
  }

  // ---------- Isolation and closed versions ----------

  @Test
  void nobodyOutsideFindsThePlan() throws Exception {
    toPlanning();
    JsonNode entry = entry(BARE);
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    for (Actor outside : List.of(other.manager, elsewhere)) {
      HttpResponse<String> read =
          outside.browser().get("/api/v1/assessments/" + id + "/evidence-plan");
      assertThat(read.statusCode()).as(read.body()).isEqualTo(404);
      HttpResponse<String> write = assign(outside, entry, Map.of("targetComponent", "database"));
      assertThat(write.statusCode()).as(write.body()).isEqualTo(404);
    }
    assertThat(entry(BARE)).isEqualTo(entry);
    assertThat(seenBy(other.tenant.id())).isZero();
    assertThat(seenBy(world.tenant.id())).isEqualTo(4);
  }

  private long seenBy(UUID tenant) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL app.tenant_id = '" + tenant + "'");
      try (var rs =
          c.createStatement().executeQuery("SELECT count(*) FROM psc.evidence_plan_entry")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  @Test
  void thePlanOfAClosedVersionNeverChanges() {
    id = world.completeSds1();
    String before = stored();
    refused(
        assign(world.manager, entry(BARE), Map.of("targetComponent", "database")),
        409,
        "VERSION_IMMUTABLE");
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_plan_entry SET target_component = 'x',"
                    + " row_version = row_version + 1 WHERE tenant_id = ?",
                world.tenant.id()))
        .hasMessageContaining("psc:version_immutable");
    assertThat(stored()).isEqualTo(before);
  }

  /** V44's own checks, as the application role and without Core's. */
  @Test
  void theDatabaseRefusesWhatCoreWouldNot() {
    toPlanning();
    String next = "UPDATE psc.evidence_plan_entry SET row_version = row_version + 1";
    String copy =
        "INSERT INTO psc.evidence_plan_entry (tenant_id, version_id, ordinal, requirement_id,"
            + " procedure_id, sources, target_component_types, methods) SELECT tenant_id,"
            + " version_id, 9, ";
    String from = ", '{}', '{}', '{}' FROM psc.evidence_plan";
    Map<String, String> refusals = new LinkedHashMap<>();
    refusals.put("DELETE FROM psc.evidence_plan_entry", "permission denied");
    refusals.put("DELETE FROM psc.evidence_plan", "permission denied");
    refusals.put(next + ", methods = '{interview}'", "permission denied");
    refusals.put(
        "UPDATE psc.evidence_plan_entry SET target_component = 'x'", "psc:evidence_plan_invalid");
    refusals.put(next + ", state = 'cancelled'", "psc:evidence_plan_state");
    refusals.put(
        next + ", owner_user_id = '" + UUID.randomUUID() + "'", "psc:evidence_plan_invalid");
    refusals.put(copy + "'SDS-9.9', NULL" + from, "psc:evidence_plan_invalid");
    refusals.put(copy + "'SDS-1.1', 'SDS-1.2.a'" + from, "psc:evidence_plan_invalid");
    refusals.put(copy + "'SDS-1.1', '" + BARE + "'" + from, "evidence_plan_entry_once");
    refusals.forEach(
        (sql, why) -> assertThatThrownBy(() -> asApp(sql)).as(sql).hasMessageContaining(why));
    // Not even the owner of the tables changes what the pack says, or deletes it.
    for (String bad :
        List.of(next + ", methods = '{interview}'", "DELETE FROM psc.evidence_plan_entry")) {
      assertThatThrownBy(() -> Fixtures.exec(bad + " WHERE tenant_id = ?", world.tenant.id()))
          .as(bad)
          .hasMessageContaining("psc:");
    }
  }

  private void asApp(String sql) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL app.tenant_id = '" + world.tenant.id() + "'");
      c.createStatement().executeUpdate(sql);
      c.rollback();
    }
  }
}
