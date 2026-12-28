package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.move;
import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.web.Cursors;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Evidence requests (V26, FR-EVP-03/04): who asks whom for what, and what an upload may answer. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class EvidenceRequestTest extends IntegrationTest {

  private static final String ENC = "SDS-EV-ENC"; // SDS-1.1
  private static final String KEYREV = "SDS-EV-KEYREV"; // SDS-1.2
  private static final LocalDate DUE = LocalDate.now(ZoneOffset.UTC).plusDays(14);

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private Actor contributor;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    contributor = world.actor("evidence_contributor");
  }

  private static String path(String assessment) {
    return "/api/v1/assessments/" + assessment + "/evidence-requests";
  }

  private static String json(Object body) {
    return Passkey.json().writeValueAsString(body);
  }

  private HttpResponse<String> ask(
      Actor by, String definition, UUID owner, LocalDate due, boolean despite) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("definitionId", definition);
    body.put("ownerUserId", owner.toString());
    body.put("dueDate", due.toString());
    body.put("despiteExistingEvidence", despite);
    return by.browser().post(path(assessmentId), json(body));
  }

  private String asked(String definition, Actor owner) {
    HttpResponse<String> response = ask(world.manager, definition, owner.userId(), DUE, false);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return Json.read(response.body()).path("evidenceRequestId").asString();
  }

  private JsonNode list(Actor by) {
    JsonNode page = ok(by.browser().get(path(assessmentId)));
    OpenApiSchemas.assertValidResponse("listEvidenceRequests", "200", page);
    return page.path("items");
  }

  private JsonNode find(String id) {
    return list(world.manager)
        .valueStream()
        .filter(r -> r.path("evidenceRequestId").asString().equals(id))
        .findFirst()
        .orElseThrow();
  }

  private HttpResponse<String> change(Actor by, String id, Map<String, Object> body, String etag) {
    return by.browser().patch("/api/v1/evidence-requests/" + id, json(body), etag);
  }

  private HttpResponse<String> change(String id, Map<String, Object> body) {
    return change(world.manager, id, body, find(id).path("etag").asString());
  }

  private HttpResponse<String> upload(Actor by, String assessment, String id, String... reqs) {
    String body =
        EvidenceFlow.body(assessment, List.of(reqs), EvidenceFlow.SIZE)
            .replaceFirst("\\}$", ",\"evidenceRequestId\":\"" + id + "\"}");
    return by.browser().post("/api/v1/evidence/uploads", body);
  }

  private static UUID uploadId(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return UUID.fromString(Json.read(response.body()).path("uploadId").asString());
  }

  private static void refused(HttpResponse<String> response, int status, String code) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(Json.read(response.body()).path("code").asString()).isEqualTo(code);
  }

  private String collection(String requirementId) {
    return requirement(world.manager, assessmentId, requirementId)
        .path("evidenceCollection")
        .asString();
  }

  private JsonNode definition(Actor by, String id) {
    JsonNode body =
        ok(by.browser().get("/api/v1/assessments/" + assessmentId + "/evidence-definitions"));
    OpenApiSchemas.assertValidResponse("listEvidenceDefinitions", "200", body);
    return body.path("items")
        .valueStream()
        .filter(d -> d.path("definitionId").asString().equals(id))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void fromTheRequestToAcceptedEvidence() {
    assertThat(definition(world.manager, ENC).path("requested").asBoolean()).isFalse();
    assertThat(definition(contributor, ENC).path("requested").isNull()).isTrue();
    assertThat(definition(contributor, ENC).path("acceptedEvidence").isNull()).isTrue();
    String id = asked(ENC, contributor);
    assertThat(definition(world.manager, ENC).path("requested").asBoolean()).isTrue();
    assertThat(collection("SDS-1.1")).isEqualTo("requested");
    JsonNode mine = list(contributor).get(0);
    assertThat(mine.path("ownedByMe").asBoolean()).isTrue();
    assertThat(mine.path("title").asString()).isEqualTo("Encryption-at-rest configuration");
    assertThat(mine.path("status").asString()).isEqualTo("requested");

    UUID upload = uploadId(upload(contributor, assessmentId, id, "SDS-1.1"));
    refused(change(id, Map.of("status", "collected")), 422, "NOTHING_COLLECTED");
    EvidenceFlow.accept(intake, world.tenant.id(), upload);
    JsonNode answered = find(id);
    assertThat(answered.path("status").asString()).isEqualTo("partially_collected");
    assertThat(answered.path("acceptedUploads").asInt()).isEqualTo(1);
    assertThat(collection("SDS-1.1")).isEqualTo("partially_collected");
    assertThat(definition(world.manager, ENC).path("acceptedEvidence").asInt()).isEqualTo(1);

    JsonNode closed = ok(change(id, Map.of("status", "collected")));
    OpenApiSchemas.assertValid("EvidenceRequest", closed);
    // Closing a request says nothing about the requirement (M2 decides).
    assertThat(collection("SDS-1.1")).isEqualTo("partially_collected");
    refused(upload(contributor, assessmentId, id, "SDS-1.1"), 409, "REQUEST_CLOSED");
    refused(
        change(id, Map.of("status", "blocked", "blockedReason", "x")), 422, "STATUS_NOT_ALLOWED");
    // Asking again needs a confirmation, because evidence exists (FR-EVP-03).
    UUID owner = contributor.userId();
    refused(ask(world.manager, ENC, owner, DUE, false), 409, "EVIDENCE_EXISTS");
    assertThat(ask(world.manager, ENC, owner, DUE, true).statusCode()).isEqualTo(201);
    // The closed one cannot be opened beside it.
    refused(change(id, Map.of("status", "requested")), 409, "REQUEST_ALREADY_OPEN");
    assertThat(audited(id))
        .containsExactly(
            "createEvidenceRequest null null",
            "evidenceRequestAnswered requested partially_collected",
            "updateEvidenceRequest partially_collected collected");
  }

  private List<String> audited(String id) {
    List<String> events = new ArrayList<>();
    try (Connection c = Fixtures.superuser();
        var select =
            c.prepareStatement(
                "SELECT action, details ->> 'previousStatus', details ->> 'status'"
                    + " FROM psc.audit_event WHERE subject_type = 'evidence_request'"
                    + " AND subject_id = ? AND outcome = 'success' ORDER BY seq")) {
      select.setString(1, id);
      var rs = select.executeQuery();
      while (rs.next()) {
        events.add(rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3));
      }
      return events;
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void onlyWhoMayUploadForTheProductIsAsked() throws Exception {
    Actor auditor = world.actor("readonly_auditor");
    Actor elsewhere = world.actor("evidence_contributor");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    Actor gone = world.actor("evidence_contributor");
    Fixtures.revokeAll(gone.userId());
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    for (UUID owner :
        List.of(
            auditor.userId(),
            elsewhere.userId(),
            gone.userId(),
            other.manager.userId(),
            UUID.randomUUID())) {
      refused(ask(world.manager, ENC, owner, DUE, false), 422, "OWNER_NOT_ELIGIBLE");
      assertThat(owners(world.manager)).doesNotContain(owner.toString());
    }
    String id = asked(ENC, contributor);
    refused(
        change(id, Map.of("ownerUserId", auditor.userId().toString())), 422, "OWNER_NOT_ELIGIBLE");
    assertThat(list(world.manager).size()).isEqualTo(1);
  }

  private List<String> owners(Actor by) {
    JsonNode body = ok(by.browser().get(ownersPath()));
    OpenApiSchemas.assertValidResponse("listEvidenceRequestOwners", "200", body);
    List<String> ids = new ArrayList<>();
    body.path("items").forEach(i -> ids.add(i.path("userId").asString()));
    return ids;
  }

  private String ownersPath() {
    return "/api/v1/assessments/" + assessmentId + "/evidence-request-owners";
  }

  /** The colleagues a manager of one product may see: whom they can ask, by email, no more. */
  @Test
  void managersOfTheProductSeeWhomTheyCanAsk() throws Exception {
    Actor limited = world.actor("compliance_manager");
    Fixtures.scopeToProducts(limited.userId(), world.productId);
    Actor colleague = world.actor("evidence_contributor");
    Fixtures.scopeToProducts(colleague.userId(), world.productId);
    assertThat(limited.browser().get("/api/v1/memberships").statusCode()).isEqualTo(403);
    assertThat(owners(limited))
        .isEqualTo(owners(world.manager))
        .contains(
            limited.userId().toString(),
            colleague.userId().toString(),
            contributor.userId().toString());
    for (JsonNode item : ok(limited.browser().get(ownersPath())).path("items")) {
      assertThat(item.propertyNames()).containsExactlyInAnyOrder("userId", "email");
      assertThat(item.path("email").asString()).contains("@");
    }

    for (Actor by : List.of(contributor, world.assessor, world.owner)) {
      assertThat(by.browser().get(ownersPath()).statusCode()).isEqualTo(403);
    }
    Fixtures.scopeToProducts(limited.userId(), UUID.randomUUID().toString());
    assertThat(limited.browser().get(ownersPath()).statusCode()).isEqualTo(404);
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    assertThat(other.manager.browser().get(ownersPath()).statusCode()).isEqualTo(404);
  }

  @Test
  void refusesWhatThePackDoesNotDefineASecondRequestAndImpossibleDates() {
    UUID owner = contributor.userId();
    refused(ask(world.manager, "SDS-EV-NONE", owner, DUE, false), 422, "UNKNOWN_DEFINITION");
    refused(
        ask(world.manager, ENC, owner, LocalDate.now(ZoneOffset.UTC).minusDays(2), false),
        422,
        "DUE_DATE_PAST");
    refused(ask(world.manager, ENC, owner, DUE.plusYears(6), false), 422, "DUE_DATE_TOO_FAR");
    asked(ENC, contributor);
    refused(ask(world.manager, ENC, owner, DUE, false), 409, "REQUEST_ALREADY_OPEN");
    for (Actor by : List.of(contributor, world.assessor, world.owner)) {
      assertThat(ask(by, KEYREV, owner, DUE, false).statusCode()).isEqualTo(403);
    }
    assertThat(collection("SDS-1.2")).isEqualTo("not_requested");
  }

  /** Whom Core accepts as owner are exactly the roles that may upload. */
  @Test
  void everyRoleThatMayUploadMayBeAskedAndNoOther() {
    String id = asked(KEYREV, contributor);
    for (String role :
        List.of(
            "org_admin",
            "compliance_manager",
            "security_manager",
            "product_owner",
            "evidence_contributor",
            "security_tester",
            "internal_assessor",
            "external_assessor",
            "lab_reviewer",
            "readonly_auditor")) {
      Actor actor = world.actor(role);
      int upload = EvidenceFlow.create(actor, assessmentId, "SDS-1.1").statusCode();
      int owner = change(id, Map.of("ownerUserId", actor.userId().toString())).statusCode();
      assertThat(owner).as(role).isEqualTo(upload == 201 ? 200 : 422);
      assertThat(actor.browser().get(ownersPath()).statusCode())
          .as(role)
          .isEqualTo(Set.of("org_admin", "compliance_manager").contains(role) ? 200 : 403);
      assertThat(owners(world.manager).contains(actor.userId().toString()))
          .as(role)
          .isEqualTo(upload == 201);
    }
  }

  @Test
  void twoAtOnceMakeOneRequest() {
    List<CompletableFuture<Integer>> both = new ArrayList<>();
    for (Actor by : List.of(world.manager, world.manager2)) {
      both.add(
          CompletableFuture.supplyAsync(
              () -> ask(by, ENC, contributor.userId(), DUE, false).statusCode()));
    }
    assertThat(both.stream().map(CompletableFuture::join)).containsExactlyInAnyOrder(201, 409);
    assertThat(list(world.manager).size()).isEqualTo(1);
    // And of two changes to the same state one is made.
    JsonNode request = list(world.manager).get(0);
    String id = request.path("evidenceRequestId").asString();
    both.clear();
    for (Actor by : List.of(world.manager, world.manager2)) {
      String due = DUE.plusDays(both.size() + 1).toString();
      both.add(
          CompletableFuture.supplyAsync(() ->
              change(by, id, Map.of("dueDate", due), request.path("etag").asString())
                  .statusCode()));
    }
    assertThat(both.stream().map(CompletableFuture::join)).containsExactlyInAnyOrder(200, 412);
  }

  /**
   * Runs {@code action} while another transaction has changed the request, then commits that one.
   */
  private <T> T whileChanging(String id, String set, java.util.function.Supplier<T> action)
      throws Exception {
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (var update =
          c.prepareStatement(
              "UPDATE psc.evidence_request SET row_version = row_version + 1, "
                  + set
                  + " WHERE id = ?::uuid")) {
        update.setString(1, id);
        assertThat(update.executeUpdate()).isEqualTo(1);
      }
      CompletableFuture<T> result = CompletableFuture.supplyAsync(action);
      long end = System.nanoTime() + 10_000_000_000L;
      while (Fixtures.count(
              "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                  + " AND wait_event_type = 'Lock' AND query LIKE '%evidence_%'")
          == 0) {
        assertThat(System.nanoTime()).as("it waits for the change").isLessThan(end);
        Thread.sleep(20);
      }
      c.commit();
      return result.join();
    }
  }

  @Test
  void aFileAcceptedWhileTheRequestIsOpenedAgainCounts() throws Exception {
    String id = asked(ENC, contributor);
    UUID upload = uploadId(upload(contributor, assessmentId, id, "SDS-1.1"));
    ok(change(id, Map.of("status", "blocked", "blockedReason", "Later")));
    whileChanging(
        id,
        "status = 'requested', blocked_reason = NULL",
        () -> EvidenceFlow.accept(intake, world.tenant.id(), upload));
    assertThat(find(id).path("status").asString()).isEqualTo("partially_collected");
  }

  @Test
  void aRequestClosedAtThisMomentTakesNoFile() throws Exception {
    String id = asked(ENC, contributor);
    UUID first = uploadId(upload(contributor, assessmentId, id, "SDS-1.1"));
    EvidenceFlow.accept(intake, world.tenant.id(), first);
    HttpResponse<String> late =
        whileChanging(
            id, "status = 'collected'", () -> upload(contributor, assessmentId, id, "SDS-1.1"));
    refused(late, 409, "REQUEST_CHANGED");
  }

  @Test
  void whatIsApprovedAsNotApplicableIsNotAskedFor() {
    String id = asked(ENC, contributor);
    Fixtures.exec(
        "UPDATE psc.requirement_status SET applicability = 'not_applicable'"
            + " WHERE requirement_id = 'SDS-1.2' AND version_id ="
            + " (SELECT version_id FROM psc.evidence_request WHERE id = ?::uuid)",
        id);
    refused(
        ask(world.manager, KEYREV, contributor.userId(), DUE, false), 422, "UNKNOWN_DEFINITION");
  }

  /** V26's own checks, as the application role and without Core's. */
  @Test
  void theDatabaseRefusesWhatCoreWouldNot() throws Exception {
    String id = asked(ENC, contributor);
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    String stranger = other.manager.userId().toString();
    String next = "UPDATE psc.evidence_request SET row_version = row_version + 1";
    String copy =
        "INSERT INTO psc.evidence_request (id, tenant_id, assessment_id, version_id,"
            + " definition_id, requirement_ids, owner_user_id, due_date, status, requested_by)"
            + " SELECT gen_random_uuid(), tenant_id, assessment_id, version_id, 'OTHER', ";
    String from = ", requested_by FROM psc.evidence_request";
    for (Map.Entry<String, String> bad :
        Map.of(
                "UPDATE psc.evidence_request SET due_date = due_date + 1",
                "psc:evidence_request_invalid",
                next + ", owner_user_id = '" + stranger + "'",
                "psc:evidence_request_invalid",
                next + ", status = 'collected'",
                "psc:evidence_request_status",
                next + ", status = 'partially_collected'",
                "psc:evidence_request_status",
                next + ", definition_id = 'X'",
                "permission denied",
                "DELETE FROM psc.evidence_request",
                "permission denied",
                copy + "'{SDS-9.9}', owner_user_id, due_date, 'requested'" + from,
                "psc:evidence_request_invalid",
                copy + "requirement_ids, owner_user_id, due_date, 'blocked'" + from,
                "psc:evidence_request_invalid",
                copy + "requirement_ids, '" + stranger + "', due_date, 'requested'" + from,
                "psc:evidence_request_invalid")
            .entrySet()) {
      assertThatThrownBy(() -> asApp(bad.getKey()))
          .as(bad.getKey())
          .hasMessageContaining(bad.getValue());
    }
    asApp(copy + "requirement_ids, owner_user_id, due_date, 'requested'" + from);
    // Not even the owner of the tables changes what was asked, or deletes it.
    for (String bad :
        List.of(
            next + ", definition_id = 'X' WHERE id = '" + id + "'",
            "DELETE FROM psc.evidence_request WHERE id = '" + id + "'")) {
      assertThatThrownBy(() -> Fixtures.exec(bad)).as(bad).hasMessageContaining("psc:");
    }
    EvidenceFlow.accept(
        intake, world.tenant.id(), uploadId(upload(contributor, assessmentId, id, "SDS-1.1")));
    ok(change(id, Map.of("status", "collected")));
    assertThatThrownBy(() -> asApp(next + ", status = 'blocked', blocked_reason = 'x'"))
        .hasMessageContaining("psc:evidence_request_status");
  }

  private void asApp(String sql) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL app.tenant_id = '" + world.tenant.id() + "'");
      assertThat(c.createStatement().executeUpdate(sql)).isPositive();
      c.rollback();
    }
  }

  @Test
  void changesNeedTheCurrentVersionAndAReasonWithoutForbiddenData() {
    String id = asked(ENC, contributor);
    String etag = find(id).path("etag").asString();
    assertThat(
            ok(change(id, Map.of("dueDate", DUE.plusDays(1).toString())))
                .path("dueDate")
                .asString())
        .isEqualTo(DUE.plusDays(1).toString());
    refused(
        change(world.manager, id, Map.of("dueDate", DUE.toString()), etag),
        412,
        "PRECONDITION_FAILED");
    refused(change(id, Map.of("status", "blocked")), 422, "REASON_REQUIRED");
    refused(change(id, Map.of("blockedReason", "why")), 422, "REASON_NOT_ALLOWED");
    // A synthetic test card number, put together here.
    String card = "4111 1111 " + "1111 1111";
    refused(
        change(id, Map.of("status", "blocked", "blockedReason", "card " + card)),
        422,
        "PROHIBITED_CONTENT");
    assertThat(change(id, Map.of("status", "partially_collected")).statusCode()).isEqualTo(400);
    JsonNode blocked =
        ok(change(id, Map.of("status", "blocked", "blockedReason", "The system is replaced")));
    assertThat(blocked.path("blockedReason").asString()).isEqualTo("The system is replaced");
    // Nothing to change: nothing is written.
    assertThat(ok(change(id, Map.of("status", "blocked"))).path("etag").asString())
        .isEqualTo(blocked.path("etag").asString());
    JsonNode again = ok(change(id, Map.of("status", "requested")));
    assertThat(again.path("status").asString()).isEqualTo("requested");
    assertThat(again.path("blockedReason").isNull()).isTrue();
    assertThat(change(contributor, id, Map.of("status", "requested"), "x").statusCode())
        .isEqualTo(403);
  }

  @Test
  void aContributorSeesAndAnswersOnlyTheirOwnRequests() {
    Actor second = world.actor("evidence_contributor");
    Actor both = world.actor("evidence_contributor", "readonly_auditor");
    String mine = asked(ENC, contributor);
    String theirs = asked(KEYREV, second);
    assertThat(list(contributor).size()).isEqualTo(1);
    assertThat(list(contributor).get(0).path("evidenceRequestId").asString()).isEqualTo(mine);
    assertThat(list(both).size()).isEqualTo(2);
    refused(upload(contributor, assessmentId, theirs, "SDS-1.2"), 404, "NOT_FOUND");
    uploadId(upload(second, assessmentId, theirs, "SDS-1.2"));
  }

  @Test
  void anUploadAnswersOnlyARequestOfItsAssessmentAndRequirements() throws Exception {
    String id = asked(ENC, contributor);
    refused(upload(contributor, assessmentId, id, "SDS-1.2"), 422, "REQUEST_MISMATCH");
    refused(upload(contributor, assessmentId, id, "SDS-1.1", "SDS-1.2"), 422, "REQUEST_MISMATCH");
    String another = world.createAssessment(world.manager);
    refused(upload(contributor, another, id, "SDS-1.1"), 422, "REQUEST_MISMATCH");
    // The database refuses the same, whatever Core does.
    UUID ofAnother = uploadId(EvidenceFlow.create(contributor, another, "SDS-1.1"));
    UUID wrongRequirement = uploadId(EvidenceFlow.create(contributor, assessmentId, "SDS-1.2"));
    for (UUID upload : List.of(ofAnother, wrongRequirement)) {
      assertThatThrownBy(() -> copyWithRequest(upload, id))
          .hasMessageContaining("psc:evidence_request_mismatch");
    }
    UUID right = uploadId(EvidenceFlow.create(contributor, assessmentId, "SDS-1.1"));
    copyWithRequest(right, id);
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = 'x', evidence_request_id = ?::uuid WHERE id = ?",
                id,
                right))
        .hasMessageContaining("psc:upload_identity_immutable");
  }

  /** A second upload like the given one, but for the request, as the application role. */
  private void copyWithRequest(UUID upload, String request) throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL app.tenant_id = '" + world.tenant.id() + "'");
      UUID id = UUID.randomUUID();
      try (var insert =
          c.prepareStatement(
              "INSERT INTO psc.evidence_upload (id, tenant_id, assessment_id, version_id,"
                  + " requirement_ids, uploaded_by, content_type, size_bytes, object_key, stage,"
                  + " evidence_request_id) SELECT ?, tenant_id, assessment_id, version_id,"
                  + " requirement_ids, uploaded_by, content_type, size_bytes,"
                  + " tenant_id || '/' || ? || '/x', 'created', ?::uuid"
                  + " FROM psc.evidence_upload WHERE id = ?")) {
        insert.setObject(1, id);
        insert.setString(2, id.toString());
        insert.setString(3, request);
        insert.setObject(4, upload);
        assertThat(insert.executeUpdate()).isEqualTo(1);
      }
      c.rollback();
    }
  }

  @Test
  void outsideTheTenantOrProductAndOnAClosedVersion() throws Exception {
    String id = asked(ENC, contributor);
    String etag = find(id).path("etag").asString();
    Actor scoped = world.actor("compliance_manager");
    Fixtures.scopeToProducts(scoped.userId(), UUID.randomUUID().toString());
    AssessmentWorld other = new AssessmentWorld(port, artifacts, "sds-1");
    for (Actor by : List.of(scoped, other.manager)) {
      refused(by.browser().get(path(assessmentId)), 404, "NOT_FOUND");
      refused(
          by.browser().get("/api/v1/assessments/" + assessmentId + "/evidence-definitions"),
          404,
          "NOT_FOUND");
      refused(ask(by, KEYREV, contributor.userId(), DUE, false), 404, "NOT_FOUND");
      refused(change(by, id, Map.of("dueDate", DUE.toString()), etag), 404, "NOT_FOUND");
    }
    refused(
        upload(other.manager, other.createAssessment(other.manager), id, "SDS-1.1"),
        404,
        "NOT_FOUND");
    move(world.manager, assessmentId, "discovery", "profile_confirmation", "cancelled");
    refused(ask(world.manager, KEYREV, contributor.userId(), DUE, false), 409, "VERSION_IMMUTABLE");
    refused(change(id, Map.of("status", "requested")), 409, "VERSION_IMMUTABLE");
    assertThat(find(id).path("versionClosed").asBoolean()).isTrue();
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_request SET row_version = row_version + 1 WHERE id = ?::uuid",
                id))
        .hasMessageContaining("psc:version_immutable");
  }

  @Test
  void pagesFollowTheDueDateAndBadCursorsAreRefused() {
    String late = asked(ENC, contributor);
    String early = asked(KEYREV, contributor);
    ok(change(early, Map.of("dueDate", DUE.minusDays(3).toString())));
    JsonNode first = ok(world.manager.browser().get(path(assessmentId) + "?limit=1"));
    assertThat(first.path("items").get(0).path("evidenceRequestId").asString()).isEqualTo(early);
    JsonNode second =
        ok(
            world
                .manager
                .browser()
                .get(
                    path(assessmentId) + "?limit=1&cursor=" + first.path("nextCursor").asString()));
    assertThat(second.path("items").get(0).path("evidenceRequestId").asString()).isEqualTo(late);
    assertThat(second.path("nextCursor").isNull()).isTrue();
    String farAway = Cursors.encode("+300000-01-01|" + UUID.randomUUID());
    for (String bad : List.of("eA", farAway)) {
      refused(
          world.manager.browser().get(path(assessmentId) + "?cursor=" + bad),
          400,
          "INVALID_CURSOR");
    }
  }
}
