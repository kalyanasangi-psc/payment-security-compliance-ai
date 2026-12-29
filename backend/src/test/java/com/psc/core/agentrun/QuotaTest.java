package com.psc.core.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.notification.internal.NotificationRuns;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** Metering and limits (V33, FR-COM-01, FR-TEN-04, NFR-SCL-04), with the limits as delivered. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class QuotaTest extends ToolListenerIntegrationTest {

  private static final long GIGABYTE = 1L << 30;
  private static final long MEGABYTE = 1L << 20;
  private static final long MICROS = 1_000_000;

  @Value("${local.server.port}")
  private int port;

  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private NotificationRuns runs;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessment;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessment = world.createAssessment(world.manager);
    runtime.bindCertificate(AgentToolSupport.thumbprint(AgentToolSupport.AI));
  }

  // ---------- Steps ----------

  /** Each in an assessment of its own: only one of a kind runs in one. */
  private HttpResponse<String> run() {
    return run(world.createAssessment(world.manager));
  }

  private HttpResponse<String> run(String assessment) {
    return world
        .manager
        .browser()
        .post("/api/v1/assessments/" + assessment + "/agent-runs", "{\"graph\":\"reporting\"}");
  }

  private HttpResponse<String> upload(long bytes) {
    return world
        .manager
        .browser()
        .post(
            "/api/v1/evidence/uploads",
            "{\"assessmentId\":\""
                + assessment
                + "\",\"requirementIds\":[\"SDS-1.1\"],\"fileName\":\"a.pdf\","
                + "\"contentType\":\"application/pdf\",\"sizeBytes\":"
                + bytes
                + "}");
  }

  private HttpResponse<String> create() {
    return world
        .manager
        .browser()
        .post(
            "/api/v1/assessments",
            "{\"environmentId\":\""
                + world.environmentId
                + "\",\"packIds\":[\""
                + world.packId
                + "\"],\"name\":\"One more\"}");
  }

  private static void refused(HttpResponse<String> response, String quota) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(429);
    JsonNode problem = Json.read(response.body());
    assertThat(problem.path("code").asString()).isEqualTo("QUOTA_EXCEEDED");
    assertThat(problem.path("quota").asString()).isEqualTo(quota);
  }

  private JsonNode usage(Actor by) {
    HttpResponse<String> response = by.browser().get("/api/v1/usage");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode body = Json.read(response.body());
    OpenApiSchemas.assertValidResponse("getUsage", "200", body);
    return body;
  }

  private long used(String quota) {
    return usage(world.manager)
        .path("limits")
        .valueStream()
        .filter(l -> quota.equals(l.path("quota").asString()))
        .findFirst()
        .orElseThrow()
        .path("used")
        .asLong();
  }

  /** Rows as they would be after a lot of work, without the triggers. */
  private static void filler(String sql) throws Exception {
    try (Connection c = Fixtures.superuser();
        var s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute("SET search_path = psc");
      s.executeUpdate(sql);
    }
  }

  private void spent(UUID runId, double dollars, String when) throws Exception {
    filler(
        "INSERT INTO ai_call (id, tenant_id, version_id, run_id, task, model, model_version,"
            + " prompt_version, prompt_digest, tokens_in, tokens_out, cost_micros, attempts,"
            + " withheld_units, latency_ms, outcome, created_at) SELECT gen_random_uuid(),"
            + " tenant_id, version_id, id, 'judge', 'simulated', '1', '1', repeat('a', 64), 1, 1, "
            + (long) (dollars * MICROS)
            + ", 1, 0, 1, 'ok', "
            + when
            + " FROM agent_run WHERE id = '"
            + runId
            + "'");
  }

  private void openAssessments(int more) throws Exception {
    filler(
        "WITH n AS (SELECT gen_random_uuid() AS id FROM generate_series(1, "
            + more
            + ")), a AS (INSERT INTO assessment SELECT n.id, a.tenant_id, a.product_id,"
            + " a.environment_id, 'Filler', 1, a.created_by, now() FROM assessment a, n WHERE a.id = '"
            + assessment
            + "' RETURNING id) INSERT INTO assessment_version (id, tenant_id, assessment_id,"
            + " version_no, lifecycle_state, rules_runtime_version, pins, created_by)"
            + " SELECT gen_random_uuid(), v.tenant_id, n.id, 1, 'created', v.rules_runtime_version,"
            + " v.pins, v.created_by FROM assessment_version v, n WHERE v.assessment_id = '"
            + assessment
            + "'");
  }

  private static UUID id(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return UUID.fromString(Json.read(response.body()).path("runId").asString());
  }

  private static <T> List<T> together(int times, Callable<T> work) throws Exception {
    try (ExecutorService pool = Executors.newFixedThreadPool(times)) {
      List<Future<T>> all = pool.invokeAll(IntStream.range(0, times).mapToObj(i -> work).toList());
      List<T> results = new java.util.ArrayList<>();
      for (Future<T> f : all) {
        results.add(f.get());
      }
      return results;
    }
  }

  private List<String> kinds(Actor person) {
    return Json.read(person.browser().get("/api/v1/notifications").body())
        .path("items")
        .valueStream()
        .map(n -> n.path("kind").asString())
        .toList();
  }

  // ---------- AI ----------

  @Test
  void aFourthRunWaitsUntilOneEnds() {
    UUID first = id(run());
    run();
    run();
    HttpResponse<String> fourth = run();
    refused(fourth, "ai_runs");
    assertThat(fourth.headers().firstValue("Retry-After")).contains("60");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND outcome = 'denied'"
                    + " AND action = 'requireQuota' AND subject_id = 'ai_runs'",
                world.tenant.id()))
        .isEqualTo(1);
    // However it ends, its place is free again: here it was given up.
    Fixtures.exec(
        "UPDATE psc.agent_run SET status = 'failed', ended_at = now() WHERE id = ?", first);
    id(run());
  }

  @Test
  void twoAtOnceDoNotShareTheLastPlace() throws Exception {
    id(run());
    id(run());
    Iterator<String> each =
        IntStream.range(0, 4)
            .mapToObj(i -> world.createAssessment(world.manager))
            .toList()
            .iterator();
    List<Integer> answers =
        together(
            4,
            () -> {
              String own;
              synchronized (each) {
                own = each.next();
              }
              return run(own).statusCode();
            });
    assertThat(answers).containsExactlyInAnyOrder(201, 429, 429, 429);
  }

  @Test
  void aRunNeedsRoomForTheMostItMayCost() throws Exception {
    UUID first = id(run(assessment));
    spent(first, 21.5, "now()");
    HttpResponse<String> second = run();
    refused(second, "ai_cost");
    long wait = Long.parseLong(second.headers().firstValue("Retry-After").orElseThrow());
    assertThat(wait).isBetween(1L, 31L * 24 * 3600 + 1);
    // Reading what is there always works.
    assertThat(
            world
                .manager
                .browser()
                .get("/api/v1/assessments/" + assessment + "/agent-runs/" + first)
                .statusCode())
        .isEqualTo(200);
  }

  @Test
  void aNewMonthStartsAtZero() throws Exception {
    UUID first = id(run());
    spent(first, 24, "date_trunc('month', now(), 'UTC') - interval '1 minute'");
    Fixtures.exec(
        "UPDATE psc.agent_run SET status = 'failed', ended_at = now() WHERE id = ?", first);
    // Its last model call may still be reported, so room for one stays for a moment.
    assertThat(used("ai_cost")).isEqualTo(MICROS / 2);
    endedBefore(first, "6 minutes");
    assertThat(used("ai_cost")).isZero();
    id(run());
    // A running one counts with the most it may cost.
    assertThat(used("ai_cost")).isEqualTo(4 * MICROS);
  }

  private static void endedBefore(UUID run, String interval) throws Exception {
    filler(
        "UPDATE agent_run SET created_at = created_at - interval '1 hour', segment_started_at ="
            + " segment_started_at - interval '1 hour', segment_ends_at = segment_ends_at"
            + " - interval '1 hour', ended_at = now() - interval '"
            + interval
            + "' WHERE id = '"
            + run
            + "'");
  }

  /** After a restart the AI service does not know what earlier segments used. */
  @Test
  void aNewSegmentMayCostTheWholeAmountAgain() throws Exception {
    UUID first = id(run());
    spent(first, 3, "now() - interval '1 hour'");
    assertThat(used("ai_cost")).isEqualTo(7 * MICROS);
    spent(first, 1, "now() + interval '1 second'");
    assertThat(used("ai_cost")).isEqualTo(7 * MICROS);
  }

  /** More refusals than there are connections: none may wait for another one's. */
  @Test
  void manyRefusalsAtOnceAreAllAnsweredAndRecorded() throws Exception {
    openAssessments(49);
    List<Integer> answers = together(40, () -> create().statusCode());
    assertThat(answers).hasSize(40).containsOnly(429);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND outcome = 'denied'"
                    + " AND action = 'requireQuota' AND subject_id = 'assessments'",
                world.tenant.id()))
        .isEqualTo(40);
  }

  // ---------- Evidence and assessments ----------

  @Test
  void nobodyReservesTheStorageWithoutSendingFiles() throws Exception {
    for (int i = 0; i < 20; i++) {
      assertThat(upload(200 * MEGABYTE).statusCode()).isEqualTo(201);
    }
    HttpResponse<String> next = upload(1);
    assertThat(next.statusCode()).isEqualTo(429);
    assertThat(Json.read(next.body()).path("code").asString()).isEqualTo("TOO_MANY_UPLOADS");
    assertThat(next.headers().firstValue("Retry-After")).contains("1800");
    assertThat(used("storage")).isEqualTo(20 * 200 * MEGABYTE);
    // No file can arrive any more: the place is free again.
    filler(
        "UPDATE evidence_upload SET created_at = now() - interval '31 minutes' WHERE tenant_id = '"
            + world.tenant.id()
            + "'");
    assertThat(used("storage")).isZero();
    assertThat(upload(1).statusCode()).isEqualTo(201);
  }

  @Test
  void evidenceNeedsRoomAndARefusedFileGivesItBack() throws Exception {
    assertThat(upload(200 * MEGABYTE).statusCode()).isEqualTo(201);
    filler(
        "UPDATE evidence_upload SET size_bytes = 200 * 1048576 WHERE tenant_id = '"
            + world.tenant.id()
            + "'");
    filler(
        "INSERT INTO evidence_upload (id, tenant_id, assessment_id, version_id, requirement_ids,"
            + " uploaded_by, file_name, content_type, size_bytes, object_key, stage)"
            + " SELECT g.id, u.tenant_id, u.assessment_id, u.version_id, u.requirement_ids,"
            + " gen_random_uuid(), u.file_name, u.content_type, u.size_bytes,"
            + " u.tenant_id || '/' || g.id || '/x', u.stage FROM evidence_upload u,"
            + " (SELECT gen_random_uuid() AS id FROM generate_series(1, 50)) g WHERE u.tenant_id = '"
            + world.tenant.id()
            + "'");
    assertThat(used("storage")).isEqualTo(51 * 200 * MEGABYTE);
    refused(upload(100 * MEGABYTE), "storage");
    assertThat(upload(10 * GIGABYTE - 51 * 200 * MEGABYTE).statusCode()).isEqualTo(201);
    refused(upload(1), "storage");
    filler(
        "UPDATE evidence_upload SET stage = 'failed', failed_at = now(),"
            + " failure_reason = 'scanner_unavailable' WHERE id = (SELECT id FROM evidence_upload"
            + " WHERE tenant_id = '"
            + world.tenant.id()
            + "' AND size_bytes = 200 * 1048576 LIMIT 1)");
    assertThat(upload(100 * MEGABYTE).statusCode()).isEqualTo(201);
  }

  @Test
  void administratorsAreToldAboutAssessmentsAndNobodyElse() throws Exception {
    openAssessments(38);
    assertThat(create().statusCode()).isEqualTo(201); // 40 of 50
    runs.events();
    assertThat(kinds(world.admin)).containsExactly("limit_near");
    assertThat(kinds(world.manager)).doesNotContain("limit_near");
    openAssessments(9);
    assertThat(create().statusCode()).isEqualTo(201);
    refused(create(), "assessments");
    runs.events();
    // The earlier notice is outdated and gone; the same level is not announced twice.
    assertThat(kinds(world.admin)).containsExactly("limit_reached");
    runs.events();
    assertThat(kinds(world.admin)).hasSize(1);
    assertThat(world.manager.browser().get("/api/v1/assessments?limit=5").statusCode())
        .isEqualTo(200);
  }

  // ---------- Requests ----------

  @Test
  void aPersonWhoAsksTooOftenWaitsAndOthersDoNot() {
    String window = "date_trunc('minute', now() + interval '1 minute')";
    usage(world.manager);
    Fixtures.exec(
        "UPDATE psc.quota_counter SET used = 599, window_start = " + window + " WHERE key = ?",
        "requests:" + world.manager.userId());
    assertThat(world.manager.browser().get("/api/v1/usage").statusCode()).isEqualTo(200);
    HttpResponse<String> refused = world.manager.browser().get("/api/v1/usage");
    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(Json.read(refused.body()).path("code").asString()).isEqualTo("TOO_MANY_REQUESTS");
    assertThat(Long.parseLong(refused.headers().firstValue("Retry-After").orElseThrow()))
        .isBetween(1L, 60L);
    world.manager.browser().get("/api/v1/usage");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND action = 'limitRequests'",
                world.tenant.id()))
        .as("one entry a minute, not one per refused request")
        .isEqualTo(1);
    assertThat(world.admin.browser().get("/api/v1/usage").statusCode()).isEqualTo(200);
    // The company's own limit stops everybody in it, and nobody else.
    Fixtures.exec(
        "UPDATE psc.quota_counter SET used = 3000, window_start = "
            + window
            + " WHERE key = 'requests' AND tenant_id = ?",
        world.tenant.id());
    assertThat(world.admin.browser().get("/api/v1/usage").statusCode()).isEqualTo(429);
    Users.SignedIn elsewhere = Users.signIn(port, Fixtures.tenant("quiet"), "org_admin");
    assertThat(elsewhere.browser().get("/api/v1/usage").statusCode()).isEqualTo(200);
    // The next minute starts at one.
    Fixtures.exec(
        "UPDATE psc.quota_counter SET window_start = now() - interval '2 minutes' WHERE tenant_id = ?",
        world.tenant.id());
    assertThat(world.manager.browser().get("/api/v1/usage").statusCode()).isEqualTo(200);
  }

  @Test
  void requestsAtTheSameMomentAreAllCounted() throws Exception {
    usage(world.manager);
    Fixtures.exec( // a window that does not end during the test
        "UPDATE psc.quota_counter SET used = 0, window_start = now() + interval '5 minutes'"
            + " WHERE tenant_id = ? AND key = 'requests'",
        world.tenant.id());
    together(8, () -> world.admin.browser().get("/api/v1/me/memberships").statusCode());
    assertThat(counted()).isEqualTo(8);
  }

  private long counted() {
    return Fixtures.count(
        "SELECT used FROM psc.quota_counter WHERE tenant_id = ? AND key = 'requests'",
        world.tenant.id());
  }

  // ---------- Who sees it ----------

  @Test
  void usageIsShownToThoseWhoManageTheCompanyOnly() throws Exception {
    UUID first = id(run());
    spent(first, 1.5, "now()");
    JsonNode usage = usage(world.manager);
    assertThat(usage.path("months").get(0).path("assessments").asLong()).isEqualTo(2);
    assertThat(usage(world.admin).path("limits")).hasSize(4);
    for (Actor other : List.of(world.owner, world.assessor, world.actor("evidence_contributor"))) {
      assertThat(other.browser().get("/api/v1/usage").statusCode()).isEqualTo(403);
    }
    Actor limited = world.actor("compliance_manager");
    Fixtures.scopeToProducts(limited.userId(), world.productId);
    assertThat(limited.browser().get("/api/v1/usage").statusCode()).isEqualTo(403);
    Users.SignedIn elsewhere = Users.signIn(port, Fixtures.tenant("other"), "org_admin");
    JsonNode theirs = Json.read(elsewhere.browser().get("/api/v1/usage").body());
    assertThat(theirs.path("months")).isEmpty();
    assertThat(theirs.path("limits").valueStream().mapToLong(l -> l.path("used").asLong()).sum())
        .isZero();
  }
}
