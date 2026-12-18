package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.AgentRuntime.StopAnswer;
import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.internal.AgentRunExpiry;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * ADR-0003 amendment 2, increment R1 (Core): a run whose AI worker was lost ends interrupted
 * ({@code segment_lost}) instead of failed, owes the AI service a segment-scoped stop, and is
 * resumed by its initiator once the stop is confirmed (V20). The setting is on here; with it off
 * (default) {@code AgentRunExpiryTest} and {@code AgentRunPendingCancelTest} show today's behaviour
 * unchanged. The recording runtime answers stops as each case scripts them.
 *
 * <p>The application's own scheduled sweep may also run during a test; every assertion holds
 * whichever sweep handles a row.
 */
// Its own context (the setting) is closed after the class so that its database pools do not stay
// cached next to the shared contexts (Postgres connection limit).
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(properties = "psc.agent-run.resume-lost-segments=true")
class AgentRunLostSegmentTest extends ToolListenerIntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private AgentRunExpiry expiry;
  @Autowired private ToolListener listener;

  private AssessmentWorld world;
  private AssessmentWorld other;
  private AgentToolSupport.ToolClient ai;

  @BeforeAll
  void setUp() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-lost-packs-1"), "sds-1");
    other = new AssessmentWorld(port, Files.createTempDirectory("psc-lost-packs-2"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new AgentToolSupport.ToolClient(AI, listener.port());
  }

  @AfterEach
  void recover() {
    runtime.recover();
  }

  // ---------- Fixtures ----------

  private record Lost(String assessment, StartedRun run) {
    UUID id() {
      return run.runId();
    }

    UUID thread() {
      return UUID.fromString(run.threadId());
    }
  }

  private StartedRun start(String assessment) {
    return AgentToolSupport.start(runtime, world.manager, assessment, "reporting", null);
  }

  /** A run whose acknowledged segment 1 passed its deadline, expired while the stop is pending. */
  private Lost lost() throws SQLException {
    String assessment = world.createAssessment(world.manager);
    StartedRun run = start(assessment);
    assertThat(acknowledged(run.runId())).isTrue();
    runtime.answerStops(StopAnswer.STOPPING);
    pastDeadline(run.runId());
    expiry.expire();
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
        .isEqualTo("interrupted");
    return new Lost(assessment, run);
  }

  /** Fixture only: as the superuser with triggers off, since V13 refuses any segment change. */
  private static void pastDeadline(UUID runId) throws SQLException {
    superuser(
        "UPDATE psc.agent_run SET segment_started_at = now() - interval '40 minutes',"
            + " segment_ends_at = now() - interval '10 minutes' WHERE id = '"
            + runId
            + "'");
  }

  private static void superuser(String sql) throws SQLException {
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(sql);
    }
  }

  private static void due(UUID runId) throws SQLException {
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET next_attempt_at = now() - interval '1 second'"
            + " WHERE run_id = '"
            + runId
            + "'");
  }

  private static String text(String sql, Object... args) {
    return Fixtures.text(sql, args);
  }

  private static boolean acknowledged(UUID runId) {
    return Fixtures.count(
            "SELECT count(*) FROM psc.agent_run WHERE id = ? AND segment_acknowledged_at IS NOT NULL",
            runId)
        == 1;
  }

  private static String queueKind(UUID runId) {
    return Fixtures.text(
        "SELECT coalesce((SELECT kind FROM psc.agent_run_pending_cancel WHERE run_id = ?), 'none')",
        runId);
  }

  private static long attempts(UUID runId) {
    return Fixtures.count(
        "SELECT coalesce(max(attempts), -1) FROM psc.agent_run_pending_cancel WHERE run_id = ?",
        runId);
  }

  private static long audits(UUID runId, String action) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action = ?",
        runId.toString(),
        action);
  }

  private String base(Lost lost) {
    return "/api/v1/assessments/" + lost.assessment() + "/agent-runs/" + lost.id();
  }

  private HttpResponse<String> resume(Lost lost) {
    return world.manager.browser().post(base(lost) + "/resume", "{}");
  }

  private static String code(HttpResponse<String> response) {
    return Json.read(response.body()).path("code").asString();
  }

  // ---------- Cases ----------

  @Test
  void aLostAcknowledgedSegmentIsResumableOnceItsStopIsConfirmed() throws Exception {
    Lost lost = lost();
    assertThat(text("SELECT end_reason FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo("segment_lost");
    assertThat(Fixtures.count("SELECT segments_lost FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo(1);
    assertThat(runtime.stopped(lost.thread(), 1)).isTrue();
    assertThat(runtime.cancelled(lost.thread())).isFalse();
    assertThat(queueKind(lost.id())).isEqualTo("stop");
    assertThat(audits(lost.id(), "agentRunExpired")).isEqualTo(1);
    // The view says why; the resume waits for the stop (review H1).
    JsonNode view = AssessmentWorld.ok(world.manager.browser().get(base(lost)));
    OpenApiSchemas.assertValidResponse("getAgentRun", "200", view);
    assertThat(view.path("endReason").asString()).isEqualTo("segment_lost");
    assertThat(view.path("segmentsLost").asInt()).isEqualTo(1);
    HttpResponse<String> pending = resume(lost);
    assertThat(pending.statusCode()).isEqualTo(409);
    assertThat(code(pending)).isEqualTo("STOP_PENDING");
    // The old worker has returned: the next sweep's stop is confirmed and the row cleared.
    runtime.answerStops(StopAnswer.CONFIRMED);
    due(lost.id());
    expiry.expire();
    assertThat(queueKind(lost.id())).isEqualTo("none");
    JsonNode resumed = AssessmentWorld.ok(resume(lost));
    assertThat(resumed.path("status").asString()).isEqualTo("running");
    assertThat(resumed.path("segmentNo").asInt()).isEqualTo(2);
    assertThat(resumed.path("endReason").isNull()).isTrue();
    assertThat(acknowledged(lost.id())).isTrue();
    AgentToolSupport.cancelIfActive(world.manager, lost.assessment(), lost.id());
  }

  @Test
  void anUnacknowledgedSegmentFailsAtItsDeadlineAsBefore() throws Exception {
    String assessment = world.createAssessment(world.manager);
    StartedRun run = start(assessment);
    // As if Core stopped between its commit and the AI service's answer.
    superuser(
        "UPDATE psc.agent_run SET segment_acknowledged_at = NULL WHERE id = '" + run.runId() + "'");
    pastDeadline(run.runId());
    expiry.expire();
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
        .isEqualTo("failed");
    assertThat(runtime.cancelled(UUID.fromString(run.threadId()))).isTrue();
  }

  @Test
  void theThirdLossFailsTheRun() throws Exception {
    String assessment = world.createAssessment(world.manager);
    StartedRun run = start(assessment);
    superuser("UPDATE psc.agent_run SET segments_lost = 2 WHERE id = '" + run.runId() + "'");
    pastDeadline(run.runId());
    expiry.expire();
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
        .isEqualTo("failed");
    assertThat(runtime.cancelled(UUID.fromString(run.threadId()))).isTrue();
  }

  @Test
  void stoppingIsPendingNotCountedAndTheSweepGoesOn() throws Exception {
    Lost first = lost();
    Lost second = lost();
    // Both stops were sent although the first answered STOPPING (round 2 M1); neither attempt
    // counted, and each is due again within 2 minutes.
    assertThat(runtime.stopped(first.thread(), 1)).isTrue();
    assertThat(runtime.stopped(second.thread(), 1)).isTrue();
    assertThat(attempts(first.id())).isZero();
    assertThat(attempts(second.id())).isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.agent_run_pending_cancel WHERE run_id IN (?, ?)"
                    + " AND next_attempt_at <= now() + interval '2 minutes'",
                first.id(),
                second.id()))
        .isEqualTo(2);
    AgentToolSupport.cancelIfActive(world.manager, first.assessment(), first.id());
    AgentToolSupport.cancelIfActive(world.manager, second.assessment(), second.id());
  }

  @Test
  void anAbandonedStopFailsTheRunAndOwesACancel() throws Exception {
    Lost lost = lost();
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET created_at = now() - interval '7 hours',"
            + " next_attempt_at = now() - interval '1 second' WHERE run_id = '"
            + lost.id()
            + "'");
    expiry.expire();
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo("failed");
    assertThat(audits(lost.id(), "agentRunStopAbandoned")).isEqualTo(1);
    // The abandoned stop became a cancel, sent by the same sweep.
    assertThat(runtime.cancelled(lost.thread())).isTrue();
    assertThat(queueKind(lost.id())).isEqualTo("none");
  }

  @Test
  void aCustomerCancelSupersedesAPendingStopAndAnOldSettleCannotClearIt() throws Exception {
    Lost lost = lost();
    String generation =
        text(
            "SELECT generation::text FROM psc.agent_run_pending_cancel WHERE run_id = ?",
            lost.id());
    long claim = attempts(lost.id());
    runtime.failOn("cancel");
    HttpResponse<String> cancelled = world.manager.browser().post(base(lost) + "/cancel", "{}");
    assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(200);
    assertThat(queueKind(lost.id())).isEqualTo("cancel");
    // The stop's in-flight settle (old claim and generation) does not delete the cancel.
    try (Connection c = Fixtures.asApp();
        PreparedStatement s =
            c.prepareStatement(
                "SELECT psc.settle_agent_run_cancels(?, ?, ?, '{}', '{}', '{}', '{}', '{}',"
                    + " '{}')")) {
      s.setArray(1, c.createArrayOf("uuid", new Object[] {lost.id()}));
      s.setArray(2, c.createArrayOf("integer", new Object[] {(int) claim}));
      s.setArray(3, c.createArrayOf("uuid", new Object[] {UUID.fromString(generation)}));
      s.execute();
    }
    assertThat(queueKind(lost.id())).isEqualTo("cancel");
    // Once the AI service answers, the sweep delivers the cancel.
    runtime.recover();
    due(lost.id());
    expiry.expire();
    assertThat(runtime.cancelled(lost.thread())).isTrue();
    assertThat(queueKind(lost.id())).isEqualTo("none");
  }

  @Test
  void aResumeThatMeetsTheOldWorkerLeavesTheRunResumable() throws Exception {
    Lost lost = lost();
    runtime.answerStops(StopAnswer.CONFIRMED);
    due(lost.id());
    expiry.expire();
    String lostAt = text("SELECT interrupted_at::text FROM psc.agent_run WHERE id = ?", lost.id());
    runtime.conflictOn("resume", "PREVIOUS_SEGMENT_ACTIVE");
    HttpResponse<String> refused = resume(lost);
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
    assertThat(code(refused)).isEqualTo("PREVIOUS_SEGMENT_ACTIVE");
    // Back to lost, no loss counted, no cancel: the thread stays resumable (round 3 M2).
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo("interrupted");
    assertThat(text("SELECT end_reason FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo("segment_lost");
    assertThat(Fixtures.count("SELECT segments_lost FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo(1);
    assertThat(runtime.cancelled(lost.thread())).isFalse();
    // The original loss time stays: the 7-day limit does not restart (review R1 M1).
    assertThat(text("SELECT interrupted_at::text FROM psc.agent_run WHERE id = ?", lost.id()))
        .isEqualTo(lostAt);
    runtime.recover();
    JsonNode resumed = AssessmentWorld.ok(resume(lost));
    assertThat(resumed.path("status").asString()).isEqualTo("running");
    AgentToolSupport.cancelIfActive(world.manager, lost.assessment(), lost.id());
  }

  @Test
  void previousSegmentActiveNeverTurnsAStartOrAReviewWaitIntoALostRun() throws Exception {
    // A start answered PREVIOUS_SEGMENT_ACTIVE fails as any refused start (review R1 M1a).
    String assessment = world.createAssessment(world.manager);
    runtime.conflictOn("start", "PREVIOUS_SEGMENT_ACTIVE");
    HttpResponse<String> started =
        world
            .manager
            .browser()
            .post("/api/v1/assessments/" + assessment + "/agent-runs", "{\"graph\":\"reporting\"}");
    assertThat(started.statusCode()).as(started.body()).isEqualTo(503);
    assertThat(text("SELECT status FROM psc.agent_run WHERE assessment_id = ?::uuid", assessment))
        .isEqualTo("failed");
    runtime.recover();
    // A run interrupted for review (reported) keeps today's behaviour: the refused resume fails
    // it (review R1 M1b).
    String other = world.createAssessment(world.manager);
    StartedRun run = start(other);
    ai.call(
        "complete_run",
        run.token(),
        run.threadId(),
        UUID.randomUUID().toString(),
        json(map("outcome", "interrupted")));
    runtime.conflictOn("resume", "PREVIOUS_SEGMENT_ACTIVE");
    HttpResponse<String> resumed =
        world
            .manager
            .browser()
            .post("/api/v1/assessments/" + other + "/agent-runs/" + run.runId() + "/resume", "{}");
    assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(503);
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
        .isEqualTo("failed");
  }

  @Test
  void theDatabaseRefusesAResumeWhileAStopIsPending() throws Exception {
    Lost lost = lost();
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      try (Statement s = app.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                s.executeUpdate(
                    "UPDATE psc.agent_run SET status = 'running', segment_no = segment_no + 1,"
                        + " segment_started_at = statement_timestamp(),"
                        + " segment_ends_at = statement_timestamp() + interval '30 minutes',"
                        + " row_version = row_version + 1 WHERE id = '"
                        + lost.id()
                        + "'"))
            .hasMessageContaining("psc:agent_run_stop_pending");
        app.rollback();
        // A live, acknowledged segment of its own tenant cannot be returned to lost (M1d).
        String assessment = world.createAssessment(world.manager);
        StartedRun live = start(assessment);
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        try (ResultSet rs =
            s.executeQuery("SELECT psc.return_agent_run_to_lost('" + live.runId() + "', 1)")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getBoolean(1)).isFalse();
        }
        app.rollback();
        AgentToolSupport.cancelIfActive(world.manager, assessment, live.runId());
      }
    }
    AgentToolSupport.cancelIfActive(world.manager, lost.assessment(), lost.id());
  }

  @Test
  void aStaleQueueRowNeverStopsTheSweepForEveryone() throws Exception {
    String assessment = world.createAssessment(world.manager);
    StartedRun stale = start(assessment);
    String second = world.createAssessment(world.manager);
    StartedRun other = start(second);
    // A row that should not exist for a running run (review R1 M2).
    superuser(
        "INSERT INTO psc.agent_run_pending_cancel (run_id, tenant_id, thread_id, attempts)"
            + " SELECT id, tenant_id, thread_id, 3 FROM psc.agent_run WHERE id = '"
            + stale.runId()
            + "'");
    pastDeadline(stale.runId());
    pastDeadline(other.runId());
    runtime.answerStops(StopAnswer.CONFIRMED);
    expiry.expire();
    for (StartedRun run : java.util.List.of(stale, other)) {
      assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
          .isEqualTo("interrupted");
      assertThat(runtime.stopped(UUID.fromString(run.threadId()), 1)).isTrue();
    }
    AgentToolSupport.cancelIfActive(world.manager, assessment, stale.runId());
    AgentToolSupport.cancelIfActive(world.manager, second, other.runId());
  }

  @Test
  void lostRunsEndAfterSevenDaysOrWhenTheirVersionCloses() throws Exception {
    Lost aged = lost();
    Lost closed = lost();
    runtime.answerStops(StopAnswer.CONFIRMED);
    superuser(
        "UPDATE psc.agent_run SET interrupted_at = now() - interval '8 days' WHERE id = '"
            + aged.id()
            + "'");
    superuser(
        "UPDATE psc.assessment_version SET immutable_at = now(), closed_reason = 'cancelled'"
            + " WHERE id = (SELECT version_id"
            + " FROM psc.agent_run WHERE id = '"
            + closed.id()
            + "')");
    expiry.expire();
    for (Lost lost : java.util.List.of(aged, closed)) {
      assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", lost.id()))
          .isEqualTo("failed");
      assertThat(audits(lost.id(), "agentRunLostExpired")).isEqualTo(1);
      assertThat(runtime.cancelled(lost.thread())).isTrue();
    }
    assertThat(
            text(
                "SELECT details ->> 'reason' FROM psc.audit_event WHERE subject_id = ?"
                    + " AND action = 'agentRunLostExpired'",
                closed.id().toString()))
        .isEqualTo("version_closed");
  }

  @Test
  void theTenantBoundDefinersStayInTheCallersTenant() throws Exception {
    Lost lost = lost();
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      try (Statement s = app.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + other.tenant.id() + "', true)");
        try (ResultSet rs =
            s.executeQuery("SELECT psc.check_agent_run_stop('" + lost.id() + "')")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getBoolean(1)).isFalse();
        }
        try (ResultSet rs =
            s.executeQuery("SELECT psc.return_agent_run_to_lost('" + lost.id() + "', 1)")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getBoolean(1)).isFalse();
        }
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        try (ResultSet rs =
            s.executeQuery("SELECT psc.check_agent_run_stop('" + lost.id() + "')")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getBoolean(1)).isTrue();
        }
        // psc_app cannot write the lost-segment columns, nor queue a stop.
        for (String sql :
            java.util.List.of(
                "UPDATE psc.agent_run SET end_reason = 'segment_lost' WHERE id = '"
                    + lost.id()
                    + "'",
                "UPDATE psc.agent_run SET segments_lost = 0 WHERE id = '" + lost.id() + "'",
                "INSERT INTO psc.agent_run_pending_cancel (run_id, tenant_id, thread_id, kind,"
                    + " segment_no) VALUES ('"
                    + lost.id()
                    + "', '"
                    + world.tenant.id()
                    + "', '"
                    + lost.thread()
                    + "', 'stop', 1)")) {
          org.assertj.core.api.Assertions.assertThatThrownBy(() -> s.execute(sql))
              .hasMessageContaining("permission denied");
          app.rollback();
          s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        }
      }
      app.rollback();
    }
    AgentToolSupport.cancelIfActive(world.manager, lost.assessment(), lost.id());
  }

  @Test
  void anEarlierSegmentsCompleteRunIsNeverReplayedInALaterSegment() {
    String assessment = world.createAssessment(world.manager);
    StartedRun run = start(assessment);
    String key = UUID.randomUUID().toString();
    String body = json(map("outcome", "interrupted"));
    HttpResponse<String> ended = ai.call("complete_run", run.token(), run.threadId(), key, body);
    assertThat(ended.statusCode()).as(ended.body()).isEqualTo(200);
    String base = "/api/v1/assessments/" + assessment + "/agent-runs/" + run.runId();
    AssessmentWorld.ok(world.manager.browser().post(base + "/resume", "{}"));
    String fresh = runtime.resumed(UUID.fromString(run.threadId())).orElseThrow().token().value();
    // The same key and body in segment 2: refused, not replayed; the run stays running.
    HttpResponse<String> again = ai.call("complete_run", fresh, run.threadId(), key, body);
    assertThat(again.statusCode()).as(again.body()).isEqualTo(403);
    assertThat(text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
        .isEqualTo("running");
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
  }
}
