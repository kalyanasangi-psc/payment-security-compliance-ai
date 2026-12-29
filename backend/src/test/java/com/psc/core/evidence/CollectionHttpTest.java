package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Connecting a system and collecting from it; the collector is played by the test. */
abstract class CollectionHttpTest extends PipelineHttpTest {

  static final String CAPABILITY = "github.branch_protection";
  static final String TOKEN = "synthetic-" + UUID.randomUUID();

  @Autowired EvidenceIntake intake;
  @Autowired EvidenceRecords records;
  @Autowired TransactionTemplate transactions;

  @TempDir Path artifacts;

  AssessmentWorld world;
  String assessmentId;
  Actor security;
  Caller collector;

  /** The company, product and pack of a test. */
  AssessmentWorld newWorld() throws Exception {
    return new AssessmentWorld(port, artifacts, "sds-1");
  }

  @BeforeEach
  void setUp() throws Exception {
    Fixtures.exec(
        "UPDATE psc.evidence_collection_job SET status = 'failed', error = 'test_over',"
            + " lease = coalesce(lease, gen_random_uuid()),"
            + " lease_until = coalesce(lease_until, now()), finished_at = now()"
            + " WHERE status IN ('queued', 'claimed', 'checking')");
    Fixtures.exec("UPDATE psc.evidence_collection_plan SET active = false, next_due_at = NULL");
    world = newWorld();
    assessmentId = world.createAssessment(world.manager);
    security = world.actor("security_manager");
    collector = new Caller(CA.client(COLLECTOR));
  }

  // ---------- Steps ----------

  String connectionBody() {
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

  static HttpResponse<String> connect(Actor by, String json) {
    ObjectNode confirmed = (ObjectNode) Passkey.json().readTree(json);
    confirmed.remove("credential");
    String assertion =
        by.key()
            .approve(by.browser(), "createConnection", "connection", "new", confirmed.toString());
    return by.browser().post("/api/v1/connections", json, Map.of("X-Step-Up-Assertion", assertion));
  }

  String connection() {
    HttpResponse<String> response = connect(security, connectionBody());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValid("Connection", body);
    return body.path("connectionId").asString();
  }

  String verified() throws Exception {
    return verified(connection());
  }

  String verified(String id) throws Exception {
    started(security.browser().post("/api/v1/connections/" + id + "/verification", "{}"));
    JsonNode job = claim();
    status(post(job, "checked", body("collectorVersion", "collector-1.0.0")), 200);
    return id;
  }

  static HttpResponse<String> plan(
      Actor by, String connection, String assessment, String schedule, String... requirements) {
    return planFor(by, connection, assessment, CAPABILITY, schedule, requirements);
  }

  static HttpResponse<String> planFor(
      Actor by,
      String connection,
      String assessment,
      String capability,
      String schedule,
      String... requirements) {
    return by.browser()
        .put(
            "/api/v1/connections/" + connection + "/plans",
            Passkey.json()
                .writeValueAsString(
                    body(
                        "assessmentId", assessment,
                        "capability", capability,
                        "requirementIds", List.of(requirements),
                        "schedule", schedule)));
  }

  String planned(String connection, String schedule) {
    JsonNode plan = ok(plan(world.manager2, connection, assessmentId, schedule, "SDS-1.1"));
    OpenApiSchemas.assertValid("CollectionPlan", plan);
    return plan.path("planId").asString();
  }

  static HttpResponse<String> start(Actor by, String connection, String plan) {
    return by.browser()
        .post("/api/v1/connections/" + connection + "/plans/" + plan + "/jobs", "{}");
  }

  static JsonNode started(HttpResponse<String> response) {
    JsonNode body = status(response, 202);
    OpenApiSchemas.assertValid("CollectionJobStarted", body);
    return body;
  }

  JsonNode claim() throws Exception {
    return status(collector.post("/internal/collections/claim", "{}"), 200);
  }

  HttpResponse<String> post(JsonNode job, String step, Map<String, Object> body) throws Exception {
    body.put("lease", job.path("lease").asString());
    return collector.post(
        "/internal/collections/" + job.path("jobId").asString() + "/" + step,
        Passkey.json().writeValueAsString(body));
  }

  HttpResponse<String> result(JsonNode job, String content) throws Exception {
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

  static UUID uploadOf(JsonNode job) {
    return Fixtures.uuid(
        "SELECT id FROM psc.evidence_upload WHERE collection_job_id = ?::uuid",
        job.path("jobId").asString());
  }

  /** The pipeline's reports for a collected file with this content. */
  EvidenceIntake.Result checked(UUID upload, String content) {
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

  UUID collect(String connection, String plan, String content) throws Exception {
    started(start(world.manager2, connection, plan));
    JsonNode job = claim();
    status(result(job, content), 200);
    return checked(uploadOf(job), content).evidenceId();
  }

  static JsonNode latest(Actor by, String connection) {
    JsonNode page = ok(by.browser().get("/api/v1/connections/" + connection + "/jobs"));
    OpenApiSchemas.assertValid("CollectionJobPage", page);
    return page.path("items").get(0);
  }

  static String code(HttpResponse<String> response, int status) {
    return status(response, status).path("code").asString();
  }
}
