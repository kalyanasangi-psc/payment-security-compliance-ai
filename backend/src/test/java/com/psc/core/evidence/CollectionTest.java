package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.ok;
import static com.psc.core.support.AssessmentWorld.requirement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Connections and what is collected through them (V35, ADR-0023 amendment 2): who may, what the
 * collector gets, and what its file becomes. The collector is played by the test. Synthetic data.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class CollectionTest extends PipelineHttpTest {

  private static final String CAPABILITY = "github.branch_protection";
  private static final String TOKEN = "synthetic-" + UUID.randomUUID();

  @Autowired private EvidenceIntake intake;
  @Autowired private EvidenceRecords records;
  @Autowired private TransactionTemplate transactions;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private Actor security;
  private Caller collector;

  @BeforeEach
  void setUp() throws Exception {
    Fixtures.exec(
        "UPDATE psc.evidence_collection_job SET status = 'failed', error = 'test_over',"
            + " lease = coalesce(lease, gen_random_uuid()),"
            + " lease_until = coalesce(lease_until, now()), finished_at = now()"
            + " WHERE status IN ('queued', 'claimed', 'checking')");
    Fixtures.exec("UPDATE psc.evidence_collection_plan SET active = false, next_due_at = NULL");
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    security = world.actor("security_manager");
    collector = new Caller(CA.client(COLLECTOR));
  }

  // ---------- Steps ----------

  private String connectionBody() {
    return Passkey.json()
        .writeValueAsString(
            body(
                "environmentId",
                world.environmentId,
                "name",
                "Practice repository",
                "provider",
                "github",
                "baseUrl",
                PRACTICE_GITHUB,
                "resource",
                "demo-shop/payments",
                "credential",
                TOKEN));
  }

  private static HttpResponse<String> connect(Actor by, String json) {
    ObjectNode confirmed = (ObjectNode) Passkey.json().readTree(json);
    confirmed.remove("credential");
    String assertion =
        by.key()
            .approve(by.browser(), "createConnection", "connection", "new", confirmed.toString());
    return by.browser().post("/api/v1/connections", json, Map.of("X-Step-Up-Assertion", assertion));
  }

  private String connection() {
    HttpResponse<String> response = connect(security, connectionBody());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValid("Connection", body);
    return body.path("connectionId").asString();
  }

  private String verified() throws Exception {
    return verified(connection());
  }

  private String verified(String id) throws Exception {
    started(security.browser().post("/api/v1/connections/" + id + "/verification", "{}"));
    JsonNode job = claim();
    status(post(job, "checked", body("collectorVersion", "collector-1.0.0")), 200);
    return id;
  }

  private static HttpResponse<String> plan(
      Actor by, String connection, String assessment, String schedule, String... requirements) {
    return by.browser()
        .put(
            "/api/v1/connections/" + connection + "/plans",
            Passkey.json()
                .writeValueAsString(
                    body(
                        "assessmentId", assessment,
                        "capability", CAPABILITY,
                        "requirementIds", List.of(requirements),
                        "schedule", schedule)));
  }

  private String planned(String connection, String schedule) {
    JsonNode plan = ok(plan(world.manager2, connection, assessmentId, schedule, "SDS-1.1"));
    OpenApiSchemas.assertValid("CollectionPlan", plan);
    return plan.path("planId").asString();
  }

  private static HttpResponse<String> start(Actor by, String connection, String plan) {
    return by.browser()
        .post("/api/v1/connections/" + connection + "/plans/" + plan + "/jobs", "{}");
  }

  private static JsonNode started(HttpResponse<String> response) {
    JsonNode body = status(response, 202);
    OpenApiSchemas.assertValid("CollectionJobStarted", body);
    return body;
  }

  private JsonNode claim() throws Exception {
    return status(collector.post("/internal/collections/claim", "{}"), 200);
  }

  private HttpResponse<String> post(JsonNode job, String step, Map<String, Object> body)
      throws Exception {
    body.put("lease", job.path("lease").asString());
    return collector.post(
        "/internal/collections/" + job.path("jobId").asString() + "/" + step,
        Passkey.json().writeValueAsString(body));
  }

  private HttpResponse<String> result(JsonNode job, String content) throws Exception {
    return post(
        job,
        "result",
        body(
            "sha256",
            EvidenceFlow.sha256(content),
            "sizeBytes",
            content.length(),
            "notRead",
            1,
            "collectorVersion",
            "collector-1.0.0"));
  }

  private static UUID uploadOf(JsonNode job) {
    return Fixtures.uuid(
        "SELECT id FROM psc.evidence_upload WHERE collection_job_id = ?::uuid",
        job.path("jobId").asString());
  }

  /** The pipeline's reports for a collected file with this content. */
  private EvidenceIntake.Result checked(UUID upload, String content) {
    String hash = EvidenceFlow.sha256(content);
    intake.received(upload, hash, content.length());
    intake.scanned(upload, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null);
    intake.parsed(upload, "parser-1.0.0", EvidenceFlow.intermediate(upload), hash);
    EvidenceIntake.Cleaned c = EvidenceFlow.cleaned(world.tenant.id(), upload);
    return intake.accepted(
        upload,
        new EvidenceIntake.Cleaned(
            c.objectKey(),
            c.integritySha256(),
            c.classification(),
            c.dlpOutcome(),
            c.rulesetVersion(),
            c.redactionCount(),
            c.categories(),
            c.transformations(),
            hash,
            c.inputSha256()));
  }

  private UUID collect(String connection, String plan, String content) throws Exception {
    started(start(world.manager2, connection, plan));
    JsonNode job = claim();
    status(result(job, content), 200);
    return checked(uploadOf(job), content).evidenceId();
  }

  private static JsonNode latest(Actor by, String connection) {
    JsonNode page = ok(by.browser().get("/api/v1/connections/" + connection + "/jobs"));
    OpenApiSchemas.assertValid("CollectionJobPage", page);
    return page.path("items").get(0);
  }

  private static String code(HttpResponse<String> response, int status) {
    return status(response, status).path("code").asString();
  }

  // ---------- Connections ----------

  @Test
  void theCredentialIsNeverReturnedAndNotStoredReadable() throws Exception {
    String id = verified();
    String list = security.browser().get("/api/v1/connections").body();
    assertThat(list).contains(id).doesNotContain(TOKEN).doesNotContain("secret");
    String everything =
        Fixtures.text(
            "SELECT (SELECT coalesce(string_agg(t::text, ''), '') FROM psc.connection t)"
                + " || (SELECT coalesce(string_agg(t::text, ''), '') FROM psc.idempotency_key t)"
                + " || (SELECT coalesce(string_agg(t::text, ''), '') FROM psc.audit_event t)"
                + " || (SELECT coalesce(string_agg(t::text, ''), '') FROM psc.outbox_event t)");
    assertThat(everything)
        .doesNotContain(TOKEN)
        .doesNotContain(java.util.HexFormat.of().formatHex(TOKEN.getBytes()));
  }

  @Test
  void creatingAndDeletingNeedAPasskeyForExactlyThis() {
    HttpResponse<String> without = security.browser().post("/api/v1/connections", connectionBody());
    assertThat(code(without, 403)).isEqualTo("STEP_UP_REQUIRED");
    // Confirmed for another repository.
    ObjectNode other = (ObjectNode) Passkey.json().readTree(connectionBody());
    other.remove("credential");
    other.put("resource", "demo-shop/other");
    String assertion =
        security
            .key()
            .approve(security.browser(), "createConnection", "connection", "new", other.toString());
    HttpResponse<String> swapped =
        security
            .browser()
            .post(
                "/api/v1/connections", connectionBody(), Map.of("X-Step-Up-Assertion", assertion));
    assertThat(code(swapped, 403)).isEqualTo("STEP_UP_INVALID");

    String id = connection();
    assertThat(code(security.browser().delete("/api/v1/connections/" + id), 403))
        .isEqualTo("STEP_UP_REQUIRED");
    String forAnother =
        security
            .key()
            .approve(
                security.browser(),
                "deleteConnection",
                "connection",
                UUID.randomUUID().toString(),
                "{}");
    assertThat(
            code(
                security
                    .browser()
                    .delete("/api/v1/connections/" + id, Map.of("X-Step-Up-Assertion", forAnother)),
                403))
        .isEqualTo("STEP_UP_INVALID");
  }

  @Test
  void onlyKnownAddressesCanBeConnected() {
    for (String address :
        List.of(
            "https://api.github.com.example.test",
            "https://api.github.com/",
            "http://api.github.com",
            "http://127.0.0.1:8092",
            "http://127.0.0.1:8091/",
            "https://169.254.169.254")) {
      ObjectNode body = (ObjectNode) Passkey.json().readTree(connectionBody());
      body.put("baseUrl", address);
      assertThat(connect(security, body.toString()).statusCode()).as(address).isEqualTo(400);
    }
    for (String resource : List.of("../payments", "demo-shop/..", "a/b/c", "a", "a/b?x")) {
      ObjectNode body = (ObjectNode) Passkey.json().readTree(connectionBody());
      body.put("resource", resource);
      assertThat(connect(security, body.toString()).statusCode()).as(resource).isEqualTo(400);
    }
  }

  @Test
  void deletingRemovesTheSecretAndEndsWhatWaits() throws Exception {
    String id = verified();
    String plan = planned(id, "daily");
    started(start(world.manager2, id, plan));
    String assertion =
        security.key().approve(security.browser(), "deleteConnection", "connection", id, "{}");
    assertThat(
            security
                .browser()
                .delete("/api/v1/connections/" + id, Map.of("X-Step-Up-Assertion", assertion))
                .statusCode())
        .isEqualTo(204);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.connection WHERE id = ?::uuid AND secret IS NULL", id))
        .isEqualTo(1);
    assertThat(claim().path("jobId").isNull()).isTrue();
    assertThat(security.browser().get("/api/v1/connections").body()).doesNotContain(id);
    assertThat(start(world.manager2, id, plan).statusCode()).isEqualTo(404);
  }

  // ---------- Who may ----------

  @Test
  void rolesAndCompaniesAndProductsAreSeparated() throws Exception {
    String id = verified();
    String plan = planned(id, "manual");
    String base = "/api/v1/connections/" + id;
    // Security managers connect; an assessor reads; a contributor does neither.
    assertThat(
            world
                .manager
                .browser()
                .post(
                    "/api/v1/connections", connectionBody(), Map.of("X-Step-Up-Assertion", "none"))
                .statusCode())
        .isEqualTo(403);
    assertThat(plan(world.assessor, id, assessmentId, "daily", "SDS-1.1").statusCode())
        .isEqualTo(403);
    assertThat(start(world.assessor, id, plan).statusCode()).isEqualTo(403);
    assertThat(world.assessor.browser().get(base + "/jobs").statusCode()).isEqualTo(200);
    Actor contributor = world.actor("evidence_contributor");
    assertThat(contributor.browser().get("/api/v1/connections").statusCode()).isEqualTo(403);
    assertThat(world.manager.browser().put(base + "/pause", "{\"paused\":true}").statusCode())
        .isEqualTo(403);

    // A security manager of another product, and one of another company.
    Actor elsewhere = world.actor("security_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    AssessmentWorld other =
        new AssessmentWorld(port, java.nio.file.Files.createTempDirectory("other"), "sds-1");
    Actor stranger = other.actor("security_manager", "compliance_manager");
    for (Actor a : List.of(elsewhere, stranger)) {
      assertThat(ok(a.browser().get("/api/v1/connections"))).isEmpty();
      assertThat(a.browser().get(base + "/plans").statusCode()).isEqualTo(404);
      assertThat(a.browser().get(base + "/jobs").statusCode()).isEqualTo(404);
      assertThat(a.browser().put(base + "/pause", "{\"paused\":true}").statusCode()).isEqualTo(404);
      assertThat(a.browser().post(base + "/verification", "{}").statusCode()).isEqualTo(404);
      assertThat(start(a, id, plan).statusCode()).isEqualTo(404);
      assertThat(a.browser().delete(base + "/plans/" + plan).statusCode()).isEqualTo(404);
      assertThat(plan(a, id, assessmentId, "daily", "SDS-1.1").statusCode()).isEqualTo(404);
      String assertion = a.key().approve(a.browser(), "deleteConnection", "connection", id, "{}");
      assertThat(a.browser().delete(base, Map.of("X-Step-Up-Assertion", assertion)).statusCode())
          .isEqualTo(404);
      assertThat(connect(a, connectionBody()).statusCode()).isEqualTo(404);
    }
    // One's own connection cannot be pointed at another company's assessment.
    assertThat(
            plan(world.manager, id, other.createAssessment(other.manager), "manual", "SDS-1.1")
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void aPlanNamesWhatIsReadableAndAssessed() throws Exception {
    String id = verified();
    assertThat(code(plan(world.manager, id, assessmentId, "manual", "SDS-9.9"), 422)).isNotEmpty();
    HttpResponse<String> foreign =
        world
            .manager
            .browser()
            .put(
                "/api/v1/connections/" + id + "/plans",
                Passkey.json()
                    .writeValueAsString(
                        body(
                            "assessmentId",
                            assessmentId,
                            "capability",
                            "jenkins.jobs",
                            "requirementIds",
                            List.of("SDS-1.1"),
                            "schedule",
                            "manual")));
    assertThat(foreign.statusCode()).isEqualTo(400);
    // Saving again changes the same plan.
    String first = planned(id, "manual");
    assertThat(planned(id, "daily")).isEqualTo(first);
  }

  @Test
  void aPersonWhoseAccessEndedCollectsNothing() throws Exception {
    String id = verified();
    Actor leaver = world.actor("compliance_manager");
    String plan = ok(plan(leaver, id, assessmentId, "manual", "SDS-1.1")).path("planId").asString();
    started(start(leaver, id, plan));
    Fixtures.revokeAll(leaver.userId());
    assertThat(claim().path("jobId").isNull()).isTrue();
    JsonNode job = latest(security, id);
    assertThat(job.path("status").asString()).isEqualTo("failed");
    assertThat(job.path("error").asString()).isEqualTo("access_ended");
    // Not the connection's failure.
    assertThat(Fixtures.count("SELECT failures FROM psc.connection WHERE id = ?::uuid", id))
        .isZero();
  }

  // ---------- What a collection becomes ----------

  @Test
  void aCollectedFileIsTrustedAndTheNextOneIsItsNextVersion() throws Exception {
    String id = verified();
    String plan = planned(id, "manual");
    started(start(world.manager2, id, plan));
    assertThat(code(start(world.manager2, id, plan), 409)).isEqualTo("COLLECTION_RUNNING");
    JsonNode job = claim();
    JsonNode assignment = job.path("assignment");
    assertThat(assignment.path("credential").asString()).isEqualTo(TOKEN);
    assertThat(assignment.path("baseUrl").asString()).isEqualTo(PRACTICE_GITHUB);
    assertThat(assignment.path("capability").asString()).isEqualTo(CAPABILITY);
    // Nothing about whose job it is.
    assertThat(job.toString())
        .doesNotContain(world.tenant.id().toString())
        .doesNotContain(assessmentId);

    JsonNode fields = status(result(job, "one"), 200).path("fields");
    assertThat(fields.isObject()).isTrue();
    // The same report again gets a form for the same upload.
    assertThat(status(result(job, "one"), 200).path("fields").isObject()).isTrue();
    assertThat(code(result(job, "other"), 409)).isEqualTo("JOB_ENDED");
    UUID evidence = checked(uploadOf(job), "one").evidenceId();

    JsonNode record = ok(world.manager.browser().get("/api/v1/evidence/records/" + evidence));
    assertThat(record.path("trustLevel").asString()).isEqualTo("T4_direct_system_api");
    assertThat(record.path("collectionMethod").asString()).isEqualTo("automatic");
    assertThat(record.toString()).contains("github").contains("demo-shop/payments");
    assertThat(latest(security, id).path("status").asString()).isEqualTo("succeeded");
    assertThat(latest(security, id).path("notRead").asInt()).isEqualTo(1);

    assertThat(collect(id, plan, "two")).isEqualTo(evidence);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_version WHERE evidence_id = ?", evidence))
        .isEqualTo(2);
    assertThat(
            Fixtures.count(
                "SELECT current_version_no FROM psc.evidence_record WHERE id = ?", evidence))
        .isEqualTo(2);

    String path = "/api/v1/evidence/records/" + evidence + "/versions";
    JsonNode history = ok(world.manager.browser().get(path));
    OpenApiSchemas.assertValidResponse("listEvidenceVersions", "200", history);
    assertThat(history.path("items").size()).isEqualTo(2);
    JsonNode newest = history.path("items").get(0);
    assertThat(newest.path("evidenceVersion").asInt()).isEqualTo(2);
    assertThat(newest.path("current").asBoolean()).isTrue();
    assertThat(newest.path("trustLevel").asString()).isEqualTo("T4_direct_system_api");
    assertThat(newest.path("contributedByMe").asBoolean()).isFalse();
    assertThat(history.path("items").get(1).path("current").asBoolean()).isFalse();
    Actor elsewhere = world.actor("compliance_manager");
    Fixtures.scopeToProducts(elsewhere.userId(), UUID.randomUUID().toString());
    assertThat(elsewhere.browser().get(path).statusCode()).isEqualTo(404);
    assertThat(
            new AssessmentWorld(port, java.nio.file.Files.createTempDirectory("other"), "sds-1")
                .manager
                .browser()
                .get(path)
                .statusCode())
        .isEqualTo(404);
    JsonNode uploads =
        ok(
            world
                .manager
                .browser()
                .get("/api/v1/assessments/" + assessmentId + "/evidence-uploads"));
    OpenApiSchemas.assertValidResponse("listUploads", "200", uploads);
    assertThat(uploads.path("items").get(0).path("collected").asBoolean()).isTrue();
    assertThat(uploads.path("items").get(0).path("replaced").asBoolean()).isFalse();
    assertThat(uploads.path("items").get(1).path("replaced").asBoolean()).isTrue();
  }

  @Test
  void aScheduledRunThatFindsTheSameMakesNoNewVersion() throws Exception {
    String id = verified();
    String plan = planned(id, "daily");
    UUID evidence = collect(id, plan, "same");
    for (String content : List.of("same", "changed")) {
      Fixtures.exec(
          "UPDATE psc.evidence_collection_plan SET next_due_at = now() WHERE id = ?::uuid", plan);
      Fixtures.count("SELECT psc.queue_due_collections(10)");
      JsonNode job = claim();
      assertThat(job.path("jobId").isNull()).isFalse();
      JsonNode delivery = status(result(job, content), 200);
      if ("same".equals(content)) {
        assertThat(delivery.path("fields").isNull()).isTrue();
        assertThat(latest(security, id).path("unchanged").asBoolean()).isTrue();
        assertThat(latest(security, id).path("status").asString()).isEqualTo("succeeded");
      } else {
        checked(uploadOf(job), content);
      }
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_version WHERE evidence_id = ?", evidence))
        .isEqualTo(2);
  }

  @Test
  void whoConnectedOrCollectedDoesNotJudge() throws Exception {
    Actor both = world.actor("security_manager", "internal_assessor");
    Actor collects = world.actor("compliance_manager", "internal_assessor");
    String id;
    HttpResponse<String> made = connect(both, connectionBody());
    id = status(made, 201).path("connectionId").asString();
    started(both.browser().post("/api/v1/connections/" + id + "/verification", "{}"));
    status(post(claim(), "checked", body("collectorVersion", "collector-1.0.0")), 200);
    String plan =
        ok(plan(collects, id, assessmentId, "manual", "SDS-1.1")).path("planId").asString();
    started(start(collects, id, plan));
    JsonNode job = claim();
    status(result(job, "settings"), 200);
    UUID evidence = checked(uploadOf(job), "settings").evidenceId();
    String reading =
        Passkey.json()
            .writeValueAsString(
                body(
                    "evidenceVersion", 1,
                    "definitionId", "SDS-EV-ENC",
                    "evidenceDate", LocalDate.now(ZoneOffset.UTC).toString(),
                    "procedureTypes", List.of("configuration_evidence"),
                    "answers", Map.of("encrypted", true)));
    String path = "/api/v1/evidence/records/" + evidence + "/readings";
    // Somebody else changed the plan and later the first person again: both had a part.
    Actor planned = world.actor("compliance_manager", "internal_assessor");
    ok(plan(planned, id, assessmentId, "manual", "SDS-1.1"));
    ok(plan(world.manager2, id, assessmentId, "manual", "SDS-1.1"));
    for (Actor a : List.of(both, collects, planned)) {
      assertThat(
              ok(a.browser()
                      .get(
                          "/api/v1/assessments/" + assessmentId + "/requirements/SDS-1.1/evidence"))
                  .path("items")
                  .get(0)
                  .path("contributedByMe")
                  .asBoolean())
          .isTrue();
      HttpResponse<String> own = a.browser().post(path, reading);
      assertThat(own.statusCode()).as(own.body()).isIn(403, 409, 422);
      assertThat(own.body()).contains("OWN");
    }
  }

  @Test
  void theCollectorCannotClaimMoreThanItsJob() throws Exception {
    String id = verified();
    String plan = planned(id, "manual");
    started(start(world.manager2, id, plan));
    JsonNode job = claim();
    // Another lease, another identity, no lease.
    ObjectNode stolen = (ObjectNode) job.deepCopy();
    stolen.put("lease", UUID.randomUUID().toString());
    assertThat(code(result(stolen, "one"), 404)).isEqualTo("UNKNOWN_JOB");
    for (String subject : List.of(SCANNER, PARSER, DLP, SWEEPER)) {
      Caller other = new Caller(CA.client(subject));
      assertThat(other.post("/internal/collections/claim", "{}").statusCode()).isEqualTo(403);
    }
    // It reports no stage of an upload, not even of its own.
    status(result(job, "one"), 200);
    assertThat(
            collector
                .report(
                    uploadOf(job),
                    "received",
                    body("sha256", EvidenceFlow.sha256("one"), "sizeBytes", 3))
                .statusCode())
        .isEqualTo(403);
    // A file other than the one it announced does not become trusted evidence.
    UUID upload = uploadOf(job);
    assertThatThrownBy(() -> checked(upload, "two")).isInstanceOf(RuntimeException.class);
    assertThat(
            Fixtures.count("SELECT count(*) FROM psc.evidence_version WHERE upload_id = ?", upload))
        .isZero();
  }

  @Test
  void threeFailuresPauseTheConnectionAndTellTheAdministrators() throws Exception {
    String id = verified();
    String plan = planned(id, "daily");
    for (int i = 0; i < 3; i++) {
      started(start(world.manager2, id, plan));
      status(post(claim(), "failed", body("reason", "access_refused")), 200);
    }
    JsonNode connection = ok(security.browser().get("/api/v1/connections")).get(0);
    assertThat(connection.path("paused").asBoolean()).isTrue();
    assertThat(connection.path("lastError").asString()).isEqualTo("access_refused");
    assertThat(code(start(world.manager2, id, plan), 409)).isEqualTo("CONNECTION_NOT_READY");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE event_type = 'connection.paused'"
                    + " AND subject_id = ?",
                id))
        .isEqualTo(1);
    // A paused connection's schedule waits.
    Fixtures.exec(
        "UPDATE psc.evidence_collection_plan SET next_due_at = now() WHERE id = ?::uuid", plan);
    Fixtures.count("SELECT psc.queue_due_collections(10)");
    assertThat(claim().path("jobId").isNull()).isTrue();
    JsonNode on =
        ok(security.browser().put("/api/v1/connections/" + id + "/pause", "{\"paused\":false}"));
    assertThat(on.path("paused").asBoolean()).isFalse();
    started(start(world.manager2, id, plan));
  }

  @Test
  void aCollectorThatDisappearedDoesNotBlockTheConnection() throws Exception {
    String id = verified();
    String plan = planned(id, "manual");
    started(start(world.manager2, id, plan));
    JsonNode job = claim();
    Fixtures.exec(
        "UPDATE psc.evidence_collection_job SET lease_until = now() - interval '1 second'"
            + " WHERE id = ?::uuid",
        job.path("jobId").asString());
    Fixtures.count("SELECT psc.expire_collection_jobs(100)");
    assertThat(latest(security, id).path("error").asString()).isEqualTo("collector_lost");
    assertThat(code(result(job, "late"), 404)).isEqualTo("UNKNOWN_JOB");
    // Our own trouble does not count against the connection, however often.
    for (int i = 0; i < 3; i++) {
      started(start(world.manager2, id, plan));
      Fixtures.exec(
          "UPDATE psc.evidence_collection_job SET lease_until = now() - interval '1 second'"
              + " WHERE id = ?::uuid",
          claim().path("jobId").asString());
      Fixtures.count("SELECT psc.expire_collection_jobs(100)");
      assertThat(latest(security, id).path("error").asString()).isEqualTo("collector_lost");
    }
    assertThat(
            Fixtures.count(
                "SELECT failures FROM psc.connection WHERE id = ?::uuid AND NOT paused", id))
        .isZero();
    started(start(world.manager2, id, plan));
  }

  @Test
  void aLeaseEndsAfterItsTime() throws Exception {
    String id = verified();
    started(start(world.manager2, id, planned(id, "manual")));
    JsonNode job = claim();
    Fixtures.exec(
        "UPDATE psc.evidence_collection_job SET lease_until = now() - interval '1 second'"
            + " WHERE id = ?::uuid",
        job.path("jobId").asString());
    assertThat(code(result(job, "late"), 404)).isEqualTo("UNKNOWN_JOB");
  }

  @Test
  void aFileThatWasNotSentIsNotAwaitedAnyMore() throws Exception {
    String id = verified();
    String plan = planned(id, "manual");
    started(start(world.manager2, id, plan));
    JsonNode lost = claim();
    status(result(lost, "one"), 200);
    status(post(lost, "failed", body("reason", "upload_failed")), 200);
    String stage = "SELECT stage FROM psc.evidence_upload WHERE id = ?";
    assertThat(Fixtures.text(stage, uploadOf(lost))).isEqualTo("failed");

    // The file arrived after all: from then on its checks decide.
    started(start(world.manager2, id, plan));
    JsonNode job = claim();
    status(result(job, "two"), 200);
    intake.received(uploadOf(job), EvidenceFlow.sha256("two"), 3);
    assertThat(code(post(job, "failed", body("reason", "upload_failed")), 409))
        .isEqualTo("JOB_ENDED");
    assertThat(latest(security, id).path("status").asString()).isEqualTo("checking");
  }

  @Test
  void aCompanyWithManyRunsDoesNotHoldUpAnother() throws Exception {
    String busy = verified();
    String plan = planned(busy, "manual");
    collect(busy, plan, "one");
    AssessmentWorld other =
        new AssessmentWorld(port, java.nio.file.Files.createTempDirectory("other"), "sds-1");
    Actor theirs = other.actor("security_manager");
    ObjectNode body = (ObjectNode) Passkey.json().readTree(connectionBody());
    body.put("environmentId", other.environmentId);
    String waiting = status(connect(theirs, body.toString()), 201).path("connectionId").asString();
    started(start(world.manager2, busy, plan)); // asked first
    started(theirs.browser().post("/api/v1/connections/" + waiting + "/verification", "{}"));
    String first = claim().path("jobId").asString();
    assertThat(
            Fixtures.uuid(
                "SELECT connection_id FROM psc.evidence_collection_job WHERE id = ?::uuid", first))
        .isEqualTo(UUID.fromString(waiting));
  }

  @Test
  void anAddressOrNameWithProhibitedDataIsRefused() {
    ObjectNode body = (ObjectNode) Passkey.json().readTree(connectionBody());
    body.put("provider", "jenkins");
    body.put("baseUrl", "https://jenkins.example.test");
    body.put("credential", "synthetic:" + TOKEN);
    body.put("resource", "folder 4111 1111 1111 1111");
    assertThat(code(connect(security, body.toString()), 400)).isEqualTo("INVALID_REQUEST");
    body.put("resource", "folder");
    body.put("baseUrl", "https://jenkins.example.test/4111111111111111");
    assertThat(code(connect(security, body.toString()), 400)).isEqualTo("INVALID_REQUEST");
  }

  /** Results of an earlier version of the assessment keep the evidence they rest on. */
  @Test
  void evidenceOfAnEarlierVersionOfTheAssessmentIsNotReplaced() throws Exception {
    String id = verified();
    String plan = planned(id, "manual");
    UUID collected = collect(id, plan, "one");
    UUID uploaded =
        EvidenceFlow.accept(
            intake, world.tenant.id(), EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.2"));
    HttpResponse<String> asked =
        world
            .manager
            .browser()
            .post("/api/v1/assessments/" + assessmentId + "/versions", "{\"reason\":\"Again\"}");
    String review = status(asked, 202).path("reviewId").asString();
    ok(AssessmentWorld.decide(world.manager2, review, "approve"));

    assertThat(code(EvidenceFlow.replace(world.manager, assessmentId, uploaded, "SDS-1.2"), 409))
        .isEqualTo("EVIDENCE_OF_EARLIER_VERSION");
    UUID next = collect(id, plan, "two");
    assertThat(next).isNotEqualTo(collected);
    for (UUID kept : List.of(collected, uploaded)) {
      assertThat(
              Fixtures.count(
                  "SELECT current_version_no FROM psc.evidence_record WHERE id = ?", kept))
          .isEqualTo(1);
    }
    // From here on the new evidence gets the versions.
    assertThat(collect(id, plan, "three")).isEqualTo(next);
  }

  @Test
  void anHourHasTenRuns() throws Exception {
    String id = verified(); // one
    String plan = planned(id, "manual");
    Fixtures.exec(
        "INSERT INTO psc.evidence_collection_job (tenant_id, connection_id, plan_id, requested_by)"
            + " SELECT tenant_id, connection_id, id, created_by"
            + " FROM psc.evidence_collection_plan WHERE id = ?::uuid",
        plan);
    status(post(claim(), "failed", body("reason", "rate_limited")), 200);
    for (int i = 0; i < 8; i++) {
      started(start(world.manager2, id, plan));
      JsonNode job = claim();
      status(result(job, "run " + i), 200);
      checked(uploadOf(job), "run " + i);
    }
    assertThat(code(start(world.manager2, id, plan), 429)).isEqualTo("TOO_MANY_COLLECTIONS");
  }

  // ---------- Newer files from people ----------

  @Test
  void aNewerFileReplacesTheOldOneAndItsAnswersNoLongerCount() {
    UUID first = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.2");
    UUID evidence = EvidenceFlow.accept(intake, world.tenant.id(), first);
    ObjectNode body =
        (ObjectNode)
            Passkey.json()
                .readTree(EvidenceFlow.body(assessmentId, List.of("SDS-1.2"), EvidenceFlow.SIZE));
    body.put("replacesEvidenceId", evidence.toString());
    // Somebody who only contributes replaces only what is theirs.
    Actor contributor = world.actor("evidence_contributor");
    assertThat(contributor.browser().post("/api/v1/evidence/uploads", body.toString()).statusCode())
        .isEqualTo(404);
    HttpResponse<String> again =
        world.manager.browser().post("/api/v1/evidence/uploads", body.toString());
    UUID upload = UUID.fromString(status(again, 201).path("uploadId").asString());
    assertThat(EvidenceFlow.accept(intake, world.tenant.id(), upload)).isEqualTo(evidence);
    JsonNode record = ok(world.manager.browser().get("/api/v1/evidence/records/" + evidence));
    assertThat(record.path("evidenceVersion").asInt()).isEqualTo(2);
    assertThat(record.path("trustLevel").asString()).isEqualTo("T2_manual_upload");
    assertThat(
            requirement(world.manager, assessmentId, "SDS-1.2")
                .path("evidenceValidation")
                .asString())
        .isNotEqualTo("sufficient");
  }

  @Test
  void collectedEvidenceIsNotReplacedByAFile() throws Exception {
    String id = verified();
    UUID evidence = collect(id, planned(id, "manual"), "settings");
    ObjectNode body =
        (ObjectNode)
            Passkey.json()
                .readTree(EvidenceFlow.body(assessmentId, List.of("SDS-1.1"), EvidenceFlow.SIZE));
    body.put("replacesEvidenceId", evidence.toString());
    assertThat(code(world.manager.browser().post("/api/v1/evidence/uploads", body.toString()), 409))
        .isEqualTo("EVIDENCE_IS_COLLECTED");
  }

  // ---------- What the AI may read ----------

  @Test
  void whatComesFromARealSystemIsNotGivenToARealModel() throws Exception {
    // The test profile names no simulated model, which counts as a real one.
    String practice = verified();
    UUID invented = collect(practice, planned(practice, "manual"), "one");
    // Connected to the real address, but nothing is sent there: the test plays the collector.
    ObjectNode github = (ObjectNode) Passkey.json().readTree(connectionBody());
    github.remove("baseUrl");
    String real =
        verified(status(connect(security, github.toString()), 201).path("connectionId").asString());
    UUID customers = collect(real, planned(real, "manual"), "two");
    TenantContextHolder.callInTenant(
        world.tenant.id(),
        () ->
            transactions.execute(status -> {
              assertThat(records.staysHere(invented)).isFalse();
              assertThat(records.staysHere(customers)).isTrue();
              UUID assessment = UUID.fromString(assessmentId);
              assertThatThrownBy(() -> records.text(customers, assessment, 1))
                  .isInstanceOf(ApiException.class)
                  .hasMessageContaining("not given to the AI");
              status.setRollbackOnly(); // the refusal ended the transaction
              return null;
            }));
  }
}
