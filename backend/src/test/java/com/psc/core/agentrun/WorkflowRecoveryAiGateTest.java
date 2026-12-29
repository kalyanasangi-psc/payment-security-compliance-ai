package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI_SUBJECT;
import static com.psc.core.agentrun.AgentToolSupport.STORES;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.internal.AgentRunExpiry;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Containers;
import com.psc.core.support.Faults;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import com.psc.core.support.TestCa;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Release gate 21, AI worker lost mid-run (NFR-AVL-06/07, FR-AI-03: "worker kill mid-run resumes
 * without duplicate side effects"; ADR-0003 amendment 2, R3). The real Python AI service keeps its
 * checkpoints in PostgreSQL (the test container, one KEK across restarts) and Core resumes lost
 * segments ({@code psc.agent-run.resume-lost-segments} on). In each case one of the worker's tool
 * calls is blocked inside Core when the worker goes away, so Core commits a result the worker never
 * sees:
 *
 * <ul>
 *   <li><b>A1</b>: the worker is killed (SIGKILL);
 *   <li><b>A2</b>: the service is stopped gracefully (SIGTERM): its execution stops without closing
 *       the thread.
 * </ul>
 *
 * After the segment's deadline Core ends the run as lost and owes it a stop; the resume is refused
 * until a restarted service confirms the stop; the initiator then resumes the same thread, which
 * continues from its checkpoint. Nothing is lost (every committed call is in Core) or duplicated
 * (the re-executed step replays by key). Report: {@code build/workflow-recovery-ai-report.json}.
 * Needs {@code uv}; never skipped.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(properties = "psc.agent-run.resume-lost-segments=true")
class WorkflowRecoveryAiGateTest extends IntegrationTest {

  static final Path REPORT = Path.of("build/workflow-recovery-ai-report.json");
  private static final Duration RUN_TIMEOUT = Duration.ofSeconds(90);
  private static final String SCRIPT =
      "{\"draft_finding\": {\"proposedStatus\": \"not_satisfied\"}}";
  private static final AiServiceProcess SERVICE = new AiServiceProcess();

  @DynamicPropertySource
  static void wiring(DynamicPropertyRegistry registry) {
    registry.add("psc.tools.port", () -> String.valueOf(SERVICE.toolPort));
    registry.add("psc.tools.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.tools.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.tools.key-store", () -> STORES.resolve("server.p12").toString());
    registry.add("psc.tools.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.tools.subject", () -> AI_SUBJECT);
    registry.add("psc.agent-runtime.url", SERVICE::url);
    registry.add("psc.agent-runtime.key-store", () -> SERVICE.coreKeyStore.toString());
    registry.add("psc.agent-runtime.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.agent-runtime.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.agent-runtime.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.agent-runtime.certificate-thumbprint", () -> SERVICE.thumbprint);
    SERVICE.registerOboKeys(registry);
  }

  private final List<Map<String, Object>> results = new ArrayList<>();

  @BeforeAll
  void checkpointDatabase() throws Exception {
    SERVICE.useCheckpointDatabase();
  }

  @AfterEach
  void stopService() {
    SERVICE.stop();
  }

  @AfterAll
  void cleanUp() throws Exception {
    write(results);
    SERVICE.close();
  }

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;
  @Autowired private AgentRunExpiry expiry;

  @Test
  void a1TheWorkerIsKilledAndTheRunResumesFromItsCheckpoint() throws Exception {
    Map<String, Object> result = scenario("A1", "AI worker killed (SIGKILL)", false);
    assertPassed(result);
  }

  @Test
  void a2TheServiceStopsGracefullyAndTheRunResumesFromItsCheckpoint() throws Exception {
    Map<String, Object> result = scenario("A2", "AI service stopped gracefully (SIGTERM)", true);
    assertPassed(result);
  }

  private void assertPassed(Map<String, Object> result) {
    assertThat(result.get("passed")).as("%s", result).isEqualTo(true);
  }

  private Map<String, Object> scenario(String id, String fault, boolean graceful) throws Exception {
    SERVICE.start("scripted", SCRIPT);
    AssessmentWorld world =
        new AssessmentWorld(port, Files.createTempDirectory("psc-gate21-ai-packs-" + id), "sds-1");
    String assessment = world.createAssessment(world.manager);
    AgentToolSupport.toScoping(world, assessment);
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.assessor, assessment, "SDS-1.1", "applicability", "applicable", "In scope"));
    AgentEvidence.readable(
        intake,
        world.tenant.id(),
        world.owner,
        assessment,
        "{\"format\":\"text\",\"units\":[{\"name\":\"a.txt\",\"format\":\"text\",\"content\":"
            + "\"The demo key review was not performed.\"}]}",
        "SDS-1.1");
    String version =
        Fixtures.text(
            "SELECT v.id::text FROM psc.assessment_version v JOIN psc.assessment a"
                + " ON a.id = v.assessment_id AND v.version_no = a.current_version_no"
                + " WHERE a.id = ?::uuid",
            assessment);

    // An uncommitted live review for SDS-1.1 (review_task_live unique index) makes the run's
    // escalation of its draft finding wait inside Core while the worker goes away; then the hold
    // is rolled back and Core commits the finding for a worker that is gone or stopping.
    Faults.Held held =
        Faults.hold(
            "INSERT INTO psc.review_task (id, tenant_id, assessment_id, version_id, product_id,"
                + " kind, subject_type, subject_ref, status, due_at, expires_at)"
                + " SELECT gen_random_uuid(), tenant_id, assessment_id, version_id, product_id,"
                + " 'finding_acceptance', 'requirement', 'SDS-1.1', 'open',"
                + " now() + interval '1 day', now() + interval '2 days'"
                + " FROM psc.review_task WHERE version_id = ?::uuid LIMIT 1",
            version);
    UUID run;
    long callsAtLoss;
    Thread stopping = null;
    try {
      run = start(world, assessment);
      awaitBlockedCall(run);
      callsAtLoss = successes(run);
      if (graceful) {
        // SIGTERM in the background (stop() waits for the process); the blocked call then returns.
        stopping = new Thread(SERVICE::stop, "ai-sigterm");
        stopping.start();
        Thread.sleep(1000);
      } else {
        SERVICE.kill();
      }
    } finally {
      held.close();
    }
    if (stopping != null) {
      stopping.join(30_000);
    }
    awaitBlockedCallDone(run, callsAtLoss);
    String thread = Fixtures.text("SELECT thread_id::text FROM psc.agent_run WHERE id = ?", run);
    boolean threadOpenAfterLoss = checkpointThreadOpen(thread);

    // The deadline passes (moved into the past, as time would): Core ends the segment as lost and
    // owes it a stop, which the gone worker cannot confirm.
    pastDeadline(run);
    expiry.expire();
    String afterExpiry = status(run);
    String endReason = Fixtures.text("SELECT end_reason FROM psc.agent_run WHERE id = ?", run);
    String base = "/api/v1/assessments/" + assessment + "/agent-runs/" + run;
    HttpResponse<String> early = world.manager.browser().post(base + "/resume", "{}");
    String earlyCode = Json.read(early.body()).path("code").asString();

    // A restarted service (same checkpoint database and KEK) confirms the stop: it does not hold
    // the thread, and the checkpoint fence is set.
    SERVICE.start("scripted", SCRIPT);
    due(run);
    expiry.expire();
    long pendingAfterStop =
        Fixtures.count("SELECT count(*) FROM psc.agent_run_pending_cancel WHERE run_id = ?", run);

    // The initiator resumes the same thread: it continues from its checkpoint.
    HttpResponse<String> resumed = world.manager.browser().post(base + "/resume", "{}");
    String finalStatus =
        resumed.statusCode() == 200
            ? awaitStatus(run, Set.of("interrupted", "completed", "failed"))
            : status(run);

    long saves =
        Fixtures.count(
            "SELECT count(*) FROM psc.agent_tool_call WHERE run_id = ?"
                + " AND tool = 'save_draft_finding' AND outcome = 'success'",
            run);
    long proposals =
        Fixtures.count(
            "SELECT count(*) FROM psc.status_proposal WHERE version_id = ?::uuid AND source = 'ai'",
            version);
    long duplicateReviews =
        Fixtures.count(
            "SELECT coalesce(sum(n - 1), 0) FROM (SELECT count(*) AS n FROM psc.review_task"
                + " WHERE assessment_id = ?::uuid AND kind = 'finding_acceptance'"
                + " AND status IN ('open', 'assigned') GROUP BY subject_ref) t",
            assessment);
    long duplicateKeys =
        Fixtures.count(
            "SELECT coalesce(sum(n - 1), 0) FROM (SELECT count(*) AS n FROM psc.agent_tool_call"
                + " WHERE run_id = ? AND outcome = 'success' AND idempotency_key IS NOT NULL"
                + " GROUP BY tool, idempotency_key) t",
            run);
    long segmentsLost = Fixtures.count("SELECT segments_lost FROM psc.agent_run WHERE id = ?", run);
    long replayed =
        Fixtures.count(
            "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action = 'agentToolCall'"
                + " AND details ->> 'outcome' = 'replayed'",
            run.toString());

    int lost = (int) Math.max(0, saves - proposals) + (saves >= 1 ? 0 : 1);
    int duplicates = (int) (Math.max(0, proposals - saves) + duplicateReviews + duplicateKeys);
    boolean behaved =
        threadOpenAfterLoss
            && "interrupted".equals(afterExpiry)
            && "segment_lost".equals(endReason)
            && early.statusCode() == 409
            && "STOP_PENDING".equals(earlyCode)
            && pendingAfterStop == 0
            && resumed.statusCode() == 200
            && Set.of("interrupted", "completed").contains(finalStatus)
            && segmentsLost == 1;
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("id", id);
    result.put("group", "agent_run");
    result.put("fault", fault + " while a save_draft_finding is blocked in Core");
    result.put("lost", lost);
    result.put("duplicates", duplicates);
    result.put("successfulCallsBeforeLoss", callsAtLoss);
    result.put("checkpointThreadOpenAfterLoss", threadOpenAfterLoss);
    result.put("runAfterDeadline", afterExpiry + "/" + endReason);
    result.put("resumeBeforeStopConfirmed", early.statusCode() + " " + earlyCode);
    result.put("stopConfirmedAfterRestart", pendingAfterStop == 0);
    result.put("resume", resumed.statusCode());
    result.put("runAfterResume", finalStatus);
    result.put("segmentsLost", segmentsLost);
    result.put("saveDraftFindingSuccesses", saves);
    result.put("aiProposals", proposals);
    result.put("replayedCalls", replayed);
    result.put("duplicateOpenReviews", duplicateReviews);
    result.put("calls", Trace.of(run));
    result.put("passed", lost == 0 && duplicates == 0 && behaved);
    results.add(result);
    AgentToolSupport.cancelIfActive(world.manager, assessment, run);
    return result;
  }

  private static UUID start(AssessmentWorld world, String assessment) {
    HttpResponse<String> started =
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + assessment + "/agent-runs",
                "{\"graph\":\"validation_gaps\"}");
    assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
    return UUID.fromString(Json.read(started.body()).path("runId").asString());
  }

  private static long successes(UUID run) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.agent_tool_call WHERE run_id = ? AND outcome = 'success'", run);
  }

  /** Waits until the call that was blocked when the worker went away has been committed. */
  private static void awaitBlockedCallDone(UUID run, long before) throws InterruptedException {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
    while (Instant.now().isBefore(deadline)) {
      if (successes(run) > before) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("the blocked call did not complete" + state(run));
  }

  private static String status(UUID run) {
    return Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", run);
  }

  /** Whether the AI service's checkpoint thread is still open (not closed by the shutdown). */
  private static boolean checkpointThreadOpen(String thread) throws Exception {
    var postgres = Containers.POSTGRES;
    String url =
        "jdbc:postgresql://"
            + postgres.getHost()
            + ":"
            + postgres.getMappedPort(
                org.testcontainers.postgresql.PostgreSQLContainer.POSTGRESQL_PORT)
            + "/psc_checkpoints";
    try (Connection c =
            DriverManager.getConnection(url, postgres.getUsername(), postgres.getPassword());
        PreparedStatement s =
            c.prepareStatement(
                "SELECT closed_at IS NULL FROM ckpt_thread WHERE thread_id = ?::uuid")) {
      s.setString(1, thread);
      try (ResultSet rs = s.executeQuery()) {
        return rs.next() && rs.getBoolean(1);
      }
    }
  }

  /** Moves the segment into the past, as the clock would (superuser, triggers off). */
  private static void pastDeadline(UUID run) throws Exception {
    superuser(
        "UPDATE psc.agent_run SET segment_started_at = now() - interval '2 minutes',"
            + " segment_ends_at = now() - interval '1 minute' WHERE id = '"
            + run
            + "'");
  }

  /** Makes the owed stop due now (fixture: as the superuser). */
  private static void due(UUID run) throws Exception {
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET next_attempt_at = now() - interval '1 second'"
            + " WHERE run_id = '"
            + run
            + "'");
  }

  private static void superuser(String sql) throws Exception {
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(sql);
    }
  }

  private static String awaitStatus(UUID run, Set<String> wanted) throws InterruptedException {
    Instant deadline = Instant.now().plus(RUN_TIMEOUT);
    String status = null;
    while (Instant.now().isBefore(deadline)) {
      status = status(run);
      if (wanted.contains(status)) {
        return status;
      }
      Thread.sleep(200);
    }
    throw new AssertionError("run " + run + " still " + status + state(run));
  }

  /** Waits until the run's call is blocked in Core; if it never is, says how far the run got. */
  private static void awaitBlockedCall(UUID run) {
    try {
      Faults.awaitLockWaiter("psc_app", Duration.ofSeconds(60));
    } catch (AssertionError e) {
      throw new AssertionError(e.getMessage() + state(run), e);
    }
  }

  /**
   * What a failure needs to be explained: the run, its tool calls, Core's database sessions and the
   * AI service's output. Read before the service is stopped, which discards its output.
   */
  private static String state(UUID run) {
    String row =
        Fixtures.text(
            "SELECT concat_ws(' ', status, 'reason=' || coalesce(end_reason, '-'),"
                + " 'segment=' || segment_no, 'started=' || segment_started_at, 'now=' || now())"
                + " FROM psc.agent_run WHERE id = ?",
            run);
    String sessions =
        Fixtures.text(
            "SELECT coalesce(string_agg(concat_ws(' ', pid, state, wait_event_type, wait_event,"
                + " left(regexp_replace(query, '\\s+', ' ', 'g'), 100)), E'\\n  '), '-')"
                + " FROM pg_stat_activity WHERE usename = ?",
            "psc_app");
    return "\nrun: "
        + row
        + "\ncalls: "
        + Trace.of(run)
        + "\npsc_app sessions:\n  "
        + sessions
        + "\nAI service:\n"
        + SERVICE.output();
  }

  /** The run's audited tool calls, for the report and failure messages. */
  private static final class Trace {
    static String of(UUID run) {
      return Fixtures.text(
          "SELECT coalesce(string_agg(concat_ws(':', details ->> 'tool', details ->> 'outcome',"
              + " details ->> 'subjectRef', details ->> 'code'), ' | ' ORDER BY seq), '-')"
              + " FROM psc.audit_event WHERE subject_id = ?",
          run.toString());
    }
  }

  static void write(List<Map<String, Object>> results) throws Exception {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("gate", 21);
    report.put("suite", "workflow-recovery-ai");
    report.put("generatedAt", Instant.now().toString());
    report.put("cases", results.size());
    report.put("lost", results.stream().mapToInt(r -> (int) r.get("lost")).sum());
    report.put("duplicates", results.stream().mapToInt(r -> (int) r.get("duplicates")).sum());
    report.put("results", results);
    report.put(
        "limitations",
        List.of(
            "A worker still alive in another process (a zombie) is covered by the AI service's"
                + " in-process tests (test_lost_segments.py) and the checkpoint fence tests, not end"
                + " to end: Core reaches one AI service URL",
            "The deadline is moved into the past by the superuser instead of waiting 30 minutes",
            "With a real model a re-executed step can send a different body under the same key;"
                + " Core answers IDEMPOTENCY_KEY_REUSED with the stored result, which the AI"
                + " service records as the committed call"));
    report.put(
        "passed",
        !results.isEmpty() && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
    Files.createDirectories(REPORT.getParent());
    Files.writeString(
        REPORT, Passkey.json().writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }
}
