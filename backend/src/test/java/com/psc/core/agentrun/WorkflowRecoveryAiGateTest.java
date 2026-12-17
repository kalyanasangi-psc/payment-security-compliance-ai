package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI_SUBJECT;
import static com.psc.core.agentrun.AgentToolSupport.STORES;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.internal.AgentRunExpiry;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.support.AssessmentWorld;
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
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Release gate 21, AI worker kill (NFR-AVL-06/07, FR-AI-03): the real Python AI service is killed
 * (SIGKILL) while one of its tool calls is blocked inside Core, so Core commits a result the worker
 * never sees. The suite measures what happens today:
 *
 * <ul>
 *   <li>the completed tool results stay in Core (none lost);
 *   <li>the run stays {@code running} until its segment deadline, then Core's expiry fails it once
 *       (a killed worker does not resume: FR-AI-03 open gap, recorded in the report);
 *   <li>a new run on the restarted service adds no duplicate proposal or open review per
 *       requirement.
 * </ul>
 *
 * <p>Report: {@code build/workflow-recovery-ai-report.json}. Needs {@code uv}; never skipped.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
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
  }

  @AfterEach
  void stopService() {
    SERVICE.stop();
  }

  @AfterAll
  static void cleanUp() {
    SERVICE.close();
  }

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;
  @Autowired private AgentRunExpiry expiry;

  @Test
  void gate21AiWorkerKilledDuringAToolCall() throws Exception {
    SERVICE.start("scripted", SCRIPT);
    AssessmentWorld world =
        new AssessmentWorld(port, Files.createTempDirectory("psc-gate21-ai-packs"), "sds-1");
    String assessment = world.createAssessment(world.manager);
    AgentToolSupport.toScoping(world, assessment);
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.assessor, assessment, "SDS-1.1", "applicability", "applicable", "In scope"));
    AgentEvidence.accepted(intake, world.tenant.id(), world.owner, assessment, "SDS-1.1");
    String version =
        Fixtures.text(
            "SELECT v.id::text FROM psc.assessment_version v JOIN psc.assessment a"
                + " ON a.id = v.assessment_id AND v.version_no = a.current_version_no"
                + " WHERE a.id = ?::uuid",
            assessment);

    // Run 1: an uncommitted live review for SDS-1.1 (review_task_live unique index) makes the
    // run's escalation of its draft finding wait inside Core. The worker is killed while it waits;
    // then the hold is rolled back, Core commits the finding and answers a dead peer.
    Faults.Held held =
        Faults.hold(
            "INSERT INTO psc.review_task (id, tenant_id, assessment_id, version_id, product_id,"
                + " kind, subject_type, subject_ref, status, due_at, expires_at)"
                + " SELECT gen_random_uuid(), tenant_id, assessment_id, version_id, product_id,"
                + " 'finding_acceptance', 'requirement', 'SDS-1.1', 'open',"
                + " now() + interval '1 day', now() + interval '2 days'"
                + " FROM psc.review_task WHERE version_id = ?::uuid LIMIT 1",
            version);
    UUID first;
    long callsAtKill;
    try {
      first = start(world, assessment);
      Faults.awaitLockWaiter("psc_app", Duration.ofSeconds(60));
      SERVICE.kill();
      callsAtKill = successes(first);
    } finally {
      held.close();
    }
    awaitBlockedCallDone(first, callsAtKill);
    String afterKill = status(first);

    // Core keeps the run "running" until its deadline; the deadline is moved into the past (as
    // time would) and the expiry sweep runs once.
    pastDeadline(first);
    expiry.expire();
    String expired = status(first);
    long expiredAudits =
        Fixtures.count(
            "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action = 'agentRunExpired'",
            first.toString());

    // Run 2 on the restarted worker: a new thread, so new idempotency keys.
    SERVICE.start("scripted", SCRIPT);
    UUID second = start(world, assessment);
    String secondStatus = awaitStatus(second, Set.of("interrupted", "completed", "failed"));

    long saves =
        Fixtures.count(
            "SELECT count(*) FROM psc.agent_tool_call WHERE run_id IN (?, ?)"
                + " AND tool = 'save_draft_finding' AND outcome = 'success'",
            first,
            second);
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
                + " WHERE run_id IN (?, ?) AND outcome = 'success' AND idempotency_key IS NOT NULL"
                + " GROUP BY run_id, tool, idempotency_key) t",
            first,
            second);

    int lost = (int) Math.max(0, saves - proposals);
    int duplicates =
        (int)
            (Math.max(0, proposals - saves)
                + duplicateReviews
                + duplicateKeys
                + Math.max(0, expiredAudits - 1));
    boolean behaved =
        "running".equals(afterKill)
            && "failed".equals(expired)
            && expiredAudits == 1
            && !"failed".equals(secondStatus);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("id", "A1");
    result.put("group", "agent_run");
    result.put("fault", "AI worker killed (SIGKILL) while a tool call is blocked in Core");
    result.put("lost", lost);
    result.put("duplicates", duplicates);
    result.put("successfulCallsBeforeKill", callsAtKill);
    result.put("firstRunAfterKill", afterKill);
    result.put("firstRunAfterExpiry", expired);
    result.put("secondRun", secondStatus);
    result.put("firstRunCalls", AgentToolSupportTrace.of(first));
    result.put("secondRunCalls", AgentToolSupportTrace.of(second));
    result.put("saveDraftFindingSuccesses", saves);
    result.put("aiProposals", proposals);
    result.put("duplicateOpenReviews", duplicateReviews);
    result.put("passed", lost == 0 && duplicates == 0 && behaved);
    write(List.of(result));

    assertThat(afterKill)
        .as("tool calls: %s", AgentToolSupportTrace.of(first))
        .isEqualTo("running");
    assertThat(expired).isEqualTo("failed");
    assertThat(expiredAudits).isEqualTo(1);
    assertThat(secondStatus)
        .as("tool calls: %s\n%s", AgentToolSupportTrace.of(second), SERVICE.output())
        .isNotEqualTo("failed");
    assertThat(lost).as("lost: saves %d, proposals %d", saves, proposals).isZero();
    assertThat(duplicates)
        .as(
            "duplicates: proposals %d saves %d reviews %d keys %d",
            proposals, saves, duplicateReviews, duplicateKeys)
        .isZero();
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

  /** Waits until the call that was blocked when the worker died has been committed by Core. */
  private static void awaitBlockedCallDone(UUID run, long before) throws InterruptedException {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
    while (Instant.now().isBefore(deadline)) {
      if (successes(run) > before) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("the blocked call did not complete: " + AgentToolSupportTrace.of(run));
  }

  private static String status(UUID run) {
    return Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", run);
  }

  /** Moves the segment into the past, as the clock would (superuser, triggers off). */
  private static void pastDeadline(UUID run) throws Exception {
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SET LOCAL session_replication_role = replica");
      }
      try (PreparedStatement s =
          c.prepareStatement(
              "UPDATE psc.agent_run SET segment_started_at = now() - interval '2 minutes',"
                  + " segment_ends_at = now() - interval '1 minute' WHERE id = ?")) {
        s.setObject(1, run);
        assertThat(s.executeUpdate()).isEqualTo(1);
      }
      c.commit();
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
    throw new AssertionError(
        "run "
            + run
            + " still "
            + status
            + "\n"
            + AgentToolSupportTrace.of(run)
            + "\n"
            + SERVICE.output());
  }

  /** The run's audited tool calls, for failure messages. */
  private static final class AgentToolSupportTrace {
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
    report.put("results", results);
    report.put(
        "limitations",
        List.of(
            "FR-AI-03 open gap: a killed worker's run is not resumed; it stays running until its"
                + " segment deadline and Core's expiry fails it. The user starts a new run",
            "The AI service uses in-memory checkpoints in this test; production uses PostgreSQL"
                + " checkpoints, which would not change the outcome while expiry fails the run",
            "The deadline is moved into the past by the superuser instead of waiting for it",
            "With a real model a re-executed step can send a different body under the same key;"
                + " Core refuses it (409) and the graph escalates: no duplicate, another path"));
    report.put("passed", results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
    Files.createDirectories(REPORT.getParent());
    Files.writeString(
        REPORT, Passkey.json().writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }
}
