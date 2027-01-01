package com.psc.core.evidence;

import static com.psc.core.evidence.PlannedAssessment.asApp;
import static com.psc.core.evidence.PlannedAssessment.refused;
import static com.psc.core.support.AssessmentWorld.created;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.OutsideAssessors;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Interviews and observations (V48, FR-EVP-02). Synthetic data only. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class FieldworkTest extends IntegrationTest {

  private static final String CARD = "4111 1111 1111 1111"; // invented test number
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
  private static final Map<String, String> ENCRYPTION = procedure("SDS-1.1", "SDS-1.1.a");
  private static final Map<String, String> KEYS = procedure("SDS-1.2", "SDS-1.2.a");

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

  private static Map<String, String> procedure(String requirement, String procedure) {
    return Map.of("requirementId", requirement, "procedureId", procedure);
  }

  private static Map<String, Object> interview() {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("method", "interview");
    body.put("heldOn", TODAY.minusDays(3).toString());
    body.put("role", "Key custodian");
    body.put("summary", "Old keys are removed once a year.\nThe last time was in spring.");
    body.put("procedures", List.of(KEYS));
    return body;
  }

  private static Map<String, Object> with(String field, Object value) {
    Map<String, Object> body = interview();
    body.put(field, value);
    return body;
  }

  private String path() {
    return "/api/v1/assessments/" + id + "/fieldwork";
  }

  private HttpResponse<String> send(Actor by, Map<String, Object> body) {
    return by.browser().post(path(), Passkey.json().writeValueAsString(body));
  }

  private String recorded(Actor by, Map<String, Object> body) {
    JsonNode answer = created(send(by, body));
    OpenApiSchemas.assertValidResponse("recordFieldwork", "201", answer);
    return answer.path("fieldworkId").asString();
  }

  private JsonNode page(Actor by, String query) {
    JsonNode page = ok(by.browser().get(path() + query));
    OpenApiSchemas.assertValid("FieldworkPage", page);
    return page;
  }

  private static List<String> ids(JsonNode page) {
    return page.path("items").valueStream().map(r -> r.path("fieldworkId").asString()).toList();
  }

  private long stored() {
    return Fixtures.count(
        "SELECT count(*) FROM psc.fieldwork_record WHERE tenant_id = ?", world.tenant.id());
  }

  private String statuses() {
    return Fixtures.text(
        "SELECT string_agg(to_jsonb(s)::text, '|' ORDER BY requirement_id)"
            + " FROM psc.requirement_status s WHERE tenant_id = ?",
        world.tenant.id());
  }

  @Test
  void anAssessorRecordsWhatWasSaidAndSeen() {
    PlannedAssessment.toPlanning(world, id);
    final String before = statuses();
    String first = recorded(world.assessor, interview());
    Map<String, Object> watched = with("method", "observation");
    watched.put("heldOn", TODAY.plusDays(1).toString()); // already today for some people
    watched.put("role", "Change of a key in the test room");
    watched.put("procedures", List.of(KEYS, ENCRYPTION, KEYS));
    String second = recorded(world.assessor2, watched);

    JsonNode page = page(world.assessor, "");
    assertThat(ids(page)).containsExactly(second, first);
    JsonNode one = page.path("items").get(1);
    assertThat(one.path("method").asString()).isEqualTo("interview");
    assertThat(one.path("heldOn").asString()).isEqualTo(TODAY.minusDays(3).toString());
    assertThat(one.path("role").asString()).isEqualTo("Key custodian");
    assertThat(one.path("summary").asString()).contains("once a year.\nThe last");
    assertThat(one.path("mine").asBoolean()).isTrue();
    assertThat(one.path("recordedBy").asString()).contains("@");
    assertThat(one.path("replaces").isNull()).isTrue();
    assertThat(one.path("replacedBy").isNull()).isTrue();
    JsonNode other = page.path("items").get(0);
    assertThat(other.path("mine").asBoolean()).isFalse();
    // Named twice, it is one procedure.
    assertThat(
            other
                .path("procedures")
                .valueStream()
                .map(p -> p.path("procedureId").asString())
                .toList())
        .containsExactly("SDS-1.1.a", "SDS-1.2.a");

    assertThat(ids(page(world.manager, "?requirementId=SDS-1.1"))).containsExactly(second);
    JsonNode newest = page(world.manager, "?limit=1");
    assertThat(ids(newest)).containsExactly(second);
    JsonNode rest = page(world.manager, "?limit=1&cursor=" + newest.path("nextCursor").asString());
    assertThat(ids(rest)).containsExactly(first);
    assertThat(rest.path("nextCursor").isNull()).isTrue();

    // It changes no status, and the audit trail has none of its words.
    assertThat(statuses()).isEqualTo(before);
    assertThat(
            Fixtures.text(
                "SELECT string_agg(details::text, '|') FROM psc.audit_event WHERE tenant_id = ?"
                    + " AND action = 'recordFieldwork'",
                world.tenant.id()))
        .contains("interview", "observation")
        .doesNotContain("custodian", "once a year", "test room");
  }

  @Test
  void sentTwiceItIsRecordedOnce() {
    PlannedAssessment.toPlanning(world, id);
    UUID key = UUID.randomUUID();
    String body = Passkey.json().writeValueAsString(interview());
    JsonNode first =
        created(world.assessor.browser().post(path(), body, key, Map.<String, String>of()));
    assertThat(created(world.assessor.browser().post(path(), body, key, Map.<String, String>of())))
        .isEqualTo(first);
    assertThat(stored()).isEqualTo(1);
    // Who lost the access gets no stored answer either.
    Fixtures.scopeToProducts(world.assessor.userId(), UUID.randomUUID().toString());
    assertThat(
            world.assessor.browser().post(path(), body, key, Map.<String, String>of()).statusCode())
        .isEqualTo(404);
  }

  @Test
  void wrongInputsAreRefused() {
    refused(send(world.assessor, interview()), 422, "PROCEDURE_NOT_PLANNED"); // no plan yet
    PlannedAssessment.toPlanning(world, id);
    List<Map<String, Object>> bad = new ArrayList<>();
    for (String field : List.of("method", "heldOn", "role", "summary", "procedures")) {
      bad.add(with(field, null));
    }
    bad.add(with("method", "test"));
    bad.add(with("heldOn", "yesterday"));
    bad.add(with("heldOn", TODAY.plusDays(2).toString()));
    bad.add(with("heldOn", TODAY.minusYears(2).minusDays(1).toString()));
    bad.add(with("role", " "));
    bad.add(with("role", "\u200b"));
    bad.add(with("role", "a\nb"));
    bad.add(with("role", "x".repeat(101)));
    bad.add(with("summary", ""));
    bad.add(with("summary", "a\u0000b"));
    bad.add(with("summary", "x".repeat(4001)));
    bad.add(with("procedures", List.of()));
    bad.add(with("procedures", Collections.singletonList(null)));
    bad.add(with("procedures", List.of(Map.of("requirementId", "SDS-1.2"))));
    bad.add(with("procedures", List.of(procedure("SDS 1", "x"))));
    bad.add(with("procedures", Collections.nCopies(51, KEYS)));
    bad.add(with("replaces", "x"));
    for (Map<String, Object> body : bad) {
      refused(send(world.assessor, body), 400, "INVALID_REQUEST");
    }
    for (Map<String, String> unplanned :
        List.of(
            procedure("SDS-1.1", "SDS-1.2.a"),
            procedure("SDS-9", "SDS-9.a"),
            procedure("SDS-1.2", "SDS-1.2.z"))) {
      refused(
          send(world.assessor, with("procedures", List.of(KEYS, unplanned))),
          422,
          "PROCEDURE_NOT_PLANNED");
    }
    for (String query : List.of("?limit=0", "?cursor=x")) {
      assertThat(world.assessor.browser().get(path() + query).statusCode()).isEqualTo(400);
    }
    assertThat(stored()).isZero();
    recorded(world.assessor, with("heldOn", TODAY.minusYears(2).toString()));
  }

  @Test
  void aCancelledProcedureTakesNoRecord() {
    PlannedAssessment.toPlanning(world, id);
    PlannedAssessment.notApplicable(world, id, "SDS-1.2");
    refused(send(world.assessor, interview()), 422, "PROCEDURE_NOT_PLANNED");
  }

  @Test
  void prohibitedDataIsRefusedAndNotStored() {
    PlannedAssessment.toPlanning(world, id);
    for (String field : List.of("role", "summary")) {
      for (String bad : List.of(CARD, "He read " + CARD.replace(" ", "") + " to me")) {
        HttpResponse<String> response = send(world.assessor, with(field, bad));
        refused(response, 422, "TEXT_PROHIBITED_DATA");
        assertThat(response.body()).doesNotContain("1111");
      }
      refused(
          send(world.assessor, with(field, "We are PCI certified")),
          422,
          "GUARDRAIL_G13_RESTRICTED_VOCABULARY");
    }
    Map<String, Object> halves = with("role", "4111 1111");
    halves.put("summary", "1111 1111");
    refused(send(world.assessor, halves), 422, "TEXT_PROHIBITED_DATA");
    assertThat(stored()).isZero();
    PlannedAssessment.noCardDataStored(world, "audit_event", "idempotency_key");
  }

  @Test
  void aCorrectionIsANewRecord() {
    PlannedAssessment.toPlanning(world, id);
    String first = recorded(world.assessor, interview());
    Map<String, Object> correction = with("summary", "The last time was in autumn.");
    correction.put("replaces", first);
    String second = recorded(world.assessor2, correction);
    JsonNode page = page(world.assessor, "");
    assertThat(ids(page)).containsExactly(second, first);
    assertThat(page.path("items").get(0).path("replaces").asString()).isEqualTo(first);
    assertThat(page.path("items").get(1).path("replacedBy").asString()).isEqualTo(second);

    refused(send(world.assessor, correction), 409, "ALREADY_REPLACED");
    correction.put("replaces", UUID.randomUUID().toString());
    assertThat(send(world.assessor, correction).statusCode()).isEqualTo(404);
    correction.put("replaces", second);
    correction.put("method", "observation");
    assertThat(send(world.assessor, correction).statusCode()).isEqualTo(404);
    assertThat(stored()).isEqualTo(2);
  }

  @Test
  void ofTwoCorrectionsAtOnceOneCounts() {
    PlannedAssessment.toPlanning(world, id);
    for (int round = 0; round < 3; round++) {
      String first = recorded(world.assessor, interview());
      Map<String, Object> correction = with("replaces", first);
      List<CompletableFuture<HttpResponse<String>>> both =
          Stream.of(world.assessor, world.assessor2)
              .map(a -> CompletableFuture.supplyAsync(() -> send(a, correction)))
              .toList();
      List<HttpResponse<String>> answers = both.stream().map(CompletableFuture::join).toList();
      assertThat(answers.stream().map(HttpResponse::statusCode))
          .containsExactlyInAnyOrder(201, 409);
      answers.stream()
          .filter(a -> a.statusCode() == 409)
          .forEach(a -> refused(a, 409, "ALREADY_REPLACED"));
    }
  }

  @Test
  void onlyAssessorsRecordAndOnlyReadersOfResultsRead() {
    PlannedAssessment.toPlanning(world, id);
    for (String role :
        List.of(
            "org_admin",
            "compliance_manager",
            "security_manager",
            "product_owner",
            "evidence_contributor",
            "security_tester",
            "readonly_auditor")) {
      Actor actor = world.actor(role);
      assertThat(send(actor, interview()).statusCode()).as(role).isEqualTo(403);
      boolean reads =
          !List.of("org_admin", "evidence_contributor", "security_tester").contains(role);
      assertThat(actor.browser().get(path()).statusCode()).as(role).isEqualTo(reads ? 200 : 403);
    }
  }

  @Test
  void anOutsideAssessorRecordsForTheirAssessmentOnly() {
    PlannedAssessment.toPlanning(world, id);
    String neighbour = world.createAssessment(world.manager);
    Actor guest = OutsideAssessors.guest(world, id);
    Actor outside = OutsideAssessors.guest(world, neighbour);
    String record = recorded(guest, interview());
    assertThat(ids(page(guest, ""))).containsExactly(record);
    // They choose the procedures from the plan, and change nothing in it.
    String plan = "/api/v1/assessments/" + id + "/evidence-plan";
    JsonNode entries = ok(guest.browser().get(plan)).path("items");
    assertThat(entries.valueStream().map(e -> e.path("procedureId").asString()))
        .contains("SDS-1.1.a", "SDS-1.2.a");
    assertThat(
            guest
                .browser()
                .post(
                    "/api/v1/evidence-plan-entries/"
                        + entries.get(0).path("evidencePlanEntryId").asString()
                        + "/assignment",
                    "{\"targetComponent\":\"database\"}",
                    Map.of("If-Match", entries.get(0).path("etag").asString()))
                .statusCode())
        .isEqualTo(403);
    assertThat(outside.browser().get(plan).statusCode()).isEqualTo(404);
    assertThat(outside.browser().get(path()).statusCode()).isEqualTo(404);
    assertThat(send(outside, interview()).statusCode()).isEqualTo(404);
  }

  @Test
  void nobodyOutsideFindsARecord() throws Exception {
    PlannedAssessment.toPlanning(world, id);
    recorded(world.assessor, interview());
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    Actor elsewhere = world.actor("internal_assessor");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    for (Actor outside : List.of(other.assessor, elsewhere)) {
      assertThat(outside.browser().get(path()).statusCode()).isEqualTo(404);
      assertThat(send(outside, interview()).statusCode()).isEqualTo(404);
    }
    for (String table : List.of("fieldwork_record", "fieldwork_procedure")) {
      assertThat(PlannedAssessment.seenBy(other.tenant.id(), table)).as(table).isZero();
      assertThat(PlannedAssessment.seenBy(world.tenant.id(), table)).as(table).isEqualTo(1);
    }
  }

  @Test
  void nothingIsRecordedForAClosedVersion() {
    PlannedAssessment.toPlanning(world, id);
    String record = recorded(world.assessor, interview());
    PlannedAssessment.close(world, id);
    refused(send(world.assessor, interview()), 409, "VERSION_IMMUTABLE");
    assertThat(ids(page(world.assessor, ""))).containsExactly(record);
    assertThatThrownBy(() -> asApp(world, world.assessor, insert("interview", "current_date")))
        .hasMessageContaining("psc:version_immutable");
  }

  private String insert(String method, String day) {
    return insert(UUID.randomUUID(), method, day, world.assessor, "NULL");
  }

  private String insert(UUID record, String method, String day, Actor by, String replaces) {
    return "INSERT INTO psc.fieldwork_record (id, tenant_id, version_id, method, held_on, role,"
        + " summary, recorded_by, replaces) VALUES ('"
        + record
        + "', '"
        + world.tenant.id()
        + "', '"
        + PlannedAssessment.versionId(id)
        + "', '"
        + method
        + "', "
        + day
        + ", 'r', 's', '"
        + by.userId()
        + "', "
        + replaces
        + ");";
  }

  private String naming(String record, String requirement, String procedure) {
    return "INSERT INTO psc.fieldwork_procedure (tenant_id, version_id, record_id, requirement_id,"
        + " procedure_id) VALUES ('"
        + world.tenant.id()
        + "', '"
        + PlannedAssessment.versionId(id)
        + "', '"
        + record
        + "', '"
        + requirement
        + "', '"
        + procedure
        + "');";
  }

  /** V48's own checks, as the application role and without Core's. */
  @Test
  void theDatabaseRefusesWhatCoreWouldNot() throws Exception {
    PlannedAssessment.toPlanning(world, id);
    String first = recorded(world.assessor, interview());
    recorded(world.assessor, with("replaces", first));
    final UUID next = UUID.randomUUID();
    String named = naming(next.toString(), "SDS-1.2", "SDS-1.2.a");
    // The way Core writes is accepted.
    asApp(
        world,
        world.assessor,
        insert(next, "interview", "current_date", world.assessor, "NULL") + named);

    Map<String, String> refusals = new LinkedHashMap<>();
    for (String table : List.of("fieldwork_record", "fieldwork_procedure")) {
      refusals.put("DELETE FROM psc." + table, "permission denied");
      refusals.put("UPDATE psc." + table + " SET tenant_id = tenant_id", "permission denied");
    }
    refusals.put(insert("interview", "current_date + 3"), "psc:fieldwork_date");
    refusals.put(insert("interview", "current_date - interval '25 months'"), "psc:fieldwork_date");
    refusals.put(insert("test", "current_date"), "fieldwork_record_method_check");
    refusals.put(insert("interview", "current_date"), "psc:fieldwork_procedures");
    refusals.put(
        insert(next, "interview", "current_date", world.manager, "NULL") + named,
        "psc:actor_mismatch");
    refusals.put(
        insert(next, "interview", "current_date", world.assessor, "'" + first + "'") + named,
        "fieldwork_record_replaced_once");
    refusals.put(
        insert(next, "observation", "current_date", world.assessor, "'" + first + "'") + named,
        "fieldwork_record_replace");
    refusals.put(
        insert(next, "interview", "current_date", world.assessor, "'" + next + "'") + named,
        "fieldwork_record_check");
    refusals.put(naming(first, "SDS-1.1", "SDS-1.1.a"), "psc:fieldwork_late");
    refusals.put(
        insert(next, "interview", "current_date", world.assessor, "NULL")
            + naming(next.toString(), "SDS-1.1", "SDS-1.2.a"),
        "psc:fieldwork_not_planned");
    refusals.forEach((sql, why) ->
        assertThatThrownBy(() -> asApp(world, world.assessor, sql))
            .as(sql)
            .hasMessageContaining(why));
    // Not even the owner of the tables changes or deletes a record.
    for (String bad :
        List.of(
            "UPDATE psc.fieldwork_record SET summary = 'x'",
            "DELETE FROM psc.fieldwork_record",
            "UPDATE psc.fieldwork_procedure SET procedure_id = 'x'",
            "DELETE FROM psc.fieldwork_procedure")) {
      assertThatThrownBy(() -> Fixtures.exec(bad + " WHERE tenant_id = ?", world.tenant.id()))
          .as(bad)
          .hasMessageContaining("psc:");
    }
  }
}
