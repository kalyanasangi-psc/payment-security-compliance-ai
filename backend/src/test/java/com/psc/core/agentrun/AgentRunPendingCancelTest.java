package com.psc.core.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.internal.AgentRunExpiry;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

/**
 * Follow-up to 1.5d (V16): the cancel owed for an expired run is kept until the AI service confirms
 * it, retried by later sweeps with a leased backoff, and given up (audited in the run's tenant)
 * after 8 attempts or 6 hours. psc_app reaches the queue only through the three definer functions.
 *
 * <p>The application's own scheduled sweep may run while a test is in progress; the assertions hold
 * whichever sweep handles a run.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentRunPendingCancelTest extends ToolListenerIntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private AgentRunExpiry expiry;

  private AssessmentWorld first;
  private AssessmentWorld second;

  @BeforeAll
  void setUp() throws Exception {
    first = new AssessmentWorld(port, Files.createTempDirectory("psc-cancel-packs-1"), "sds-1");
    second = new AssessmentWorld(port, Files.createTempDirectory("psc-cancel-packs-2"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AgentToolSupport.AI));
  }

  private StartedRun start(AssessmentWorld world) {
    String assessment = world.createAssessment(world.manager);
    return AgentToolSupport.start(runtime, world.manager, assessment, "reporting", null);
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

  /** Makes a pending cancel due now (fixture: as the superuser). */
  private static void due(UUID runId) throws SQLException {
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET next_attempt_at = now() - interval '1 second'"
            + " WHERE run_id = '"
            + runId
            + "'");
  }

  private static long pending(UUID runId) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.agent_run_pending_cancel WHERE run_id = ?", runId);
  }

  private static long attempts(UUID runId) {
    return Fixtures.count(
        "SELECT coalesce(max(attempts), -1) FROM psc.agent_run_pending_cancel WHERE run_id = ?",
        runId);
  }

  private static boolean isDue(UUID runId) {
    return Fixtures.count(
            "SELECT count(*) FROM psc.agent_run_pending_cancel WHERE run_id = ?"
                + " AND next_attempt_at <= now()",
            runId)
        == 1;
  }

  private static UUID thread(StartedRun run) {
    return UUID.fromString(run.threadId());
  }

  private static void await(java.util.function.BooleanSupplier condition)
      throws InterruptedException {
    for (int i = 0; i < 200 && !condition.getAsBoolean(); i++) {
      Thread.sleep(25);
    }
  }

  @Test
  void aCancelTheRuntimeDidNotConfirmIsRetriedOnceItRecovers() throws Exception {
    StartedRun run = start(first);
    try {
      runtime.failOn("cancel");
      pastDeadline(run.runId());
      expiry.expire();
      await(() -> pending(run.runId()) == 1);
      // Failed, still owed its cancel, counted as one attempt and leased away from the next sweep.
      assertThat(Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", run.runId()))
          .isEqualTo("failed");
      assertThat(pending(run.runId())).isEqualTo(1);
      assertThat(runtime.cancelled(thread(run))).isFalse();
      assertThat(isDue(run.runId())).isFalse();
      // Not due yet: a sweep leaves it alone.
      expiry.expire();
      assertThat(runtime.cancelled(thread(run))).isFalse();
    } finally {
      runtime.recover();
    }
    // The runtime is back and the backoff has passed: a later sweep sends it and clears it.
    due(run.runId());
    expiry.expire();
    await(() -> pending(run.runId()) == 0);
    assertThat(runtime.cancelled(thread(run))).isTrue();
    assertThat(pending(run.runId())).isZero();
    // The run itself is unchanged by the retry: failed, ended, audited once.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'agentRunExpired'"
                    + " AND subject_id = ?",
                run.runId().toString()))
        .isEqualTo(1);
  }

  @Test
  void cancelsNotSentAfterAnUnconfirmedOneStayDueWithoutUsingAnAttempt() throws Exception {
    StartedRun tried = start(first);
    StartedRun skipped = start(second);
    try {
      runtime.failOn("cancel");
      pastDeadline(tried.runId());
      pastDeadline(skipped.runId());
      expiry.expire();
      await(() -> pending(tried.runId()) == 1 && pending(skipped.runId()) == 1);
    } finally {
      runtime.recover();
    }
    // The sweep stopped at the first unconfirmed cancel (whichever of the two came first): that one
    // keeps its attempt and its lease, the other is due again with no attempt counted.
    List<UUID> ids = List.of(tried.runId(), skipped.runId());
    assertThat(ids.stream().filter(id -> attempts(id) == 1 && !isDue(id)).count()).isEqualTo(1);
    assertThat(ids.stream().filter(id -> attempts(id) == 0 && isDue(id)).count()).isEqualTo(1);
    // The runtime recovered: both are sent and cleared.
    due(tried.runId());
    due(skipped.runId());
    expiry.expire();
    await(() -> pending(tried.runId()) + pending(skipped.runId()) == 0);
    assertThat(runtime.cancelled(thread(tried))).isTrue();
    assertThat(runtime.cancelled(thread(skipped))).isTrue();
  }

  @Test
  void concurrentSweepsClaimEachPendingCancelOnce() throws Exception {
    List<UUID> owed = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      StartedRun run = start(i == 1 ? second : first);
      pastDeadline(run.runId());
      owed.add(run.runId());
    }
    // Expire through the function alone (no cancels sent), then make the cancels due.
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      s.execute("SELECT run_id FROM psc.expire_agent_runs(100, false)");
    }
    for (UUID run : owed) {
      due(run);
    }
    List<UUID> byFirst;
    List<UUID> bySecond;
    try (Connection one = Fixtures.asApp();
        Connection two = Fixtures.asApp()) {
      one.setAutoCommit(false);
      two.setAutoCommit(false);
      // The first claim holds its rows; the second skips them instead of waiting or repeating them.
      byFirst = claim(one);
      bySecond = claim(two);
      one.commit();
      two.commit();
    }
    assertThat(bySecond).noneMatch(byFirst::contains);
    // Once committed the claim is a lease: a third sweep gets none of them either.
    try (Connection three = Fixtures.asApp()) {
      assertThat(claim(three)).noneMatch(owed::contains);
    }
    for (UUID run : owed) {
      // Claimed exactly once (here or by the application's own sweep, which then cleared it).
      assertThat(attempts(run)).isIn(-1L, 2L);
      if (attempts(run) == 2) {
        assertThat(
                Fixtures.count(
                    "SELECT count(*) FROM psc.agent_run_pending_cancel WHERE run_id = ?"
                        + " AND next_attempt_at BETWEEN now() + interval '3 minutes'"
                        + " AND now() + interval '5 minutes'",
                    run))
            .isEqualTo(1);
      }
    }
    // Settling clears confirmed ones at their claim number; unknown ids are ignored.
    List<UUID> confirmed = new ArrayList<>(owed);
    confirmed.add(UUID.randomUUID());
    settle(confirmed, 2, List.of(UUID.randomUUID()), 2);
    for (UUID run : owed) {
      assertThat(pending(run)).isZero();
    }
  }

  /**
   * Settles every id at the same claim number, with its current generation (V20 fence; a random one
   * for an id with no row), as {@code psc_app}.
   */
  private static void settle(
      List<UUID> confirmed, int confirmedClaim, List<UUID> unsent, int unsentClaim)
      throws SQLException {
    try (Connection c = Fixtures.asApp();
        PreparedStatement s =
            c.prepareStatement(
                "SELECT psc.settle_agent_run_cancels(?, ?, ?, ?, ?, ?, '{}', '{}', '{}')")) {
      s.setArray(1, c.createArrayOf("uuid", confirmed.toArray()));
      s.setArray(
          2, c.createArrayOf("integer", confirmed.stream().map(id -> confirmedClaim).toArray()));
      s.setArray(
          3, c.createArrayOf("uuid", confirmed.stream().map(id -> generation(id)).toArray()));
      s.setArray(4, c.createArrayOf("uuid", unsent.toArray()));
      s.setArray(5, c.createArrayOf("integer", unsent.stream().map(id -> unsentClaim).toArray()));
      s.setArray(6, c.createArrayOf("uuid", unsent.stream().map(id -> generation(id)).toArray()));
      s.execute();
    }
  }

  private static UUID generation(UUID run) {
    return UUID.fromString(
        Fixtures.text(
            "SELECT coalesce((SELECT generation::text FROM psc.agent_run_pending_cancel"
                + " WHERE run_id = ?), gen_random_uuid()::text)",
            run));
  }

  @Test
  void aSettleAfterAnotherSweepReclaimedTheCancelChangesNothing() throws Exception {
    StartedRun run = start(first);
    pastDeadline(run.runId());
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      s.execute("SELECT run_id FROM psc.expire_agent_runs(100, false)");
    }
    // Sweep A claims it (claim 2); its lease runs out; sweep B claims it again (claim 3).
    due(run.runId());
    try (Connection a = Fixtures.asApp()) {
      assertThat(claim(a)).contains(run.runId());
    }
    due(run.runId());
    try (Connection b = Fixtures.asApp()) {
      assertThat(claim(b)).contains(run.runId());
    }
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET next_attempt_at = now() + interval '8 minutes'"
            + " WHERE run_id = '"
            + run.runId()
            + "'");
    // A's late settle, either way, leaves B's claim alone: not cleared, not made due, not
    // uncounted.
    settle(List.of(), 2, List.of(run.runId()), 2);
    settle(List.of(run.runId()), 2, List.of(), 2);
    assertThat(attempts(run.runId())).isEqualTo(3);
    assertThat(isDue(run.runId())).isFalse();
    // B's own settle does clear it.
    settle(List.of(run.runId()), 3, List.of(), 3);
    assertThat(pending(run.runId())).isZero();
  }

  @Test
  void aCancelThatThrowsCountsAsAnUnconfirmedAttempt() throws Exception {
    StartedRun run = start(first);
    try {
      // Not the runtime's own failure type: the sweep must still count the attempt and stop.
      runtime.observe(operation -> {
        if ("cancel".equals(operation)) {
          throw new IllegalStateException("simulated unexpected failure");
        }
      });
      pastDeadline(run.runId());
      try {
        expiry.expire();
      } catch (IllegalStateException expected) {
        // Rethrown by this sweep after it settled (the scheduled sweep may have taken the run).
      }
      await(() -> pending(run.runId()) == 1);
    } finally {
      runtime.recover();
    }
    assertThat(attempts(run.runId())).isEqualTo(1);
    assertThat(isDue(run.runId())).isFalse();
    assertThat(runtime.cancelled(thread(run))).isFalse();
    due(run.runId());
    expiry.expire();
    await(() -> pending(run.runId()) == 0);
    assertThat(runtime.cancelled(thread(run))).isTrue();
  }

  private String runsOf(String assessment) {
    return "/api/v1/assessments/" + assessment + "/agent-runs";
  }

  private static UUID runOf(String assessment) {
    return Fixtures.uuid("SELECT id FROM psc.agent_run WHERE assessment_id = ?::uuid", assessment);
  }

  private static UUID threadOf(UUID runId) {
    return Fixtures.uuid("SELECT thread_id FROM psc.agent_run WHERE id = ?", runId);
  }

  @Test
  void aFailedStartWhoseCancelIsNotConfirmedIsQueuedAndRetried() throws Exception {
    String assessment = first.createAssessment(first.manager);
    try {
      runtime.failOn("start", "cancel");
      assertThat(
              first
                  .manager
                  .browser()
                  .post(runsOf(assessment), "{\"graph\":\"reporting\"}", UUID.randomUUID(), true)
                  .statusCode())
          .isEqualTo(503);
    } finally {
      runtime.recover();
    }
    UUID run = runOf(assessment);
    assertThat(Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", run))
        .isEqualTo("failed");
    // Queued in the run's tenant, born claimed once (the compensating cancel just failed).
    assertThat(attempts(run)).isEqualTo(1);
    assertThat(isDue(run)).isFalse();
    assertThat(
            Fixtures.uuid(
                "SELECT tenant_id FROM psc.agent_run_pending_cancel WHERE run_id = ?", run))
        .isEqualTo(first.tenant.id());
    due(run);
    expiry.expire();
    await(() -> pending(run) == 0);
    assertThat(pending(run)).isZero();
    assertThat(runtime.cancelled(threadOf(run))).isTrue();
  }

  @Test
  void aFailedStartWhoseCancelIsConfirmedLeavesNothingQueued() {
    String assessment = first.createAssessment(first.manager);
    try {
      runtime.failOn("start");
      assertThat(
              first
                  .manager
                  .browser()
                  .post(runsOf(assessment), "{\"graph\":\"reporting\"}", UUID.randomUUID(), true)
                  .statusCode())
          .isEqualTo(503);
    } finally {
      runtime.recover();
    }
    UUID run = runOf(assessment);
    assertThat(runtime.cancelled(threadOf(run))).isTrue();
    assertThat(pending(run)).isZero();
  }

  @Test
  void aCustomerCancelTheRuntimeDidNotConfirmIsQueuedAndRetried() throws Exception {
    StartedRun run = start(second);
    String assessment =
        Fixtures.text("SELECT assessment_id::text FROM psc.agent_run WHERE id = ?", run.runId());
    try {
      runtime.failOn("cancel");
      assertThat(
              AssessmentWorld.ok(
                      second
                          .manager
                          .browser()
                          .post(runsOf(assessment) + "/" + run.runId() + "/cancel", "{}"))
                  .path("status")
                  .asString())
          .isEqualTo("cancelled");
    } finally {
      runtime.recover();
    }
    assertThat(attempts(run.runId())).isEqualTo(1);
    assertThat(
            Fixtures.uuid(
                "SELECT tenant_id FROM psc.agent_run_pending_cancel WHERE run_id = ?", run.runId()))
        .isEqualTo(second.tenant.id());
    due(run.runId());
    expiry.expire();
    await(() -> pending(run.runId()) == 0);
    assertThat(runtime.cancelled(thread(run))).isTrue();
  }

  /**
   * Since V20 psc_app cannot write the queue at all; it queues a cancel only through {@code
   * queue_agent_run_cancel}, in its own tenant, for a run it ended in the same transaction.
   */
  @Test
  void theAppRoleQueuesOnlyRunsItEndedInTheSameTransactionOfItsTenant() throws Exception {
    StartedRun live = start(first);
    StartedRun ended = start(first);
    AgentToolSupport.cancelIfActive(
        first.manager,
        Fixtures.text("SELECT assessment_id::text FROM psc.agent_run WHERE id = ?", ended.runId()),
        ended.runId());
    superuser("DELETE FROM psc.agent_run_pending_cancel WHERE run_id = '" + ended.runId() + "'");
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      try (Statement s = app.createStatement()) {
        // No tenant context: refused.
        assertThatThrownBy(() -> s.execute(queue(live)))
            .hasMessageContaining("psc:tenant_context_missing");
        app.rollback();
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        // The direct insert of V17 is gone.
        assertThatThrownBy(() -> s.execute(insert(first.tenant.id(), ended)))
            .hasMessageContaining("permission denied");
        app.rollback();
        // A running (or interrupted, resumable) run is never queued for a cancel.
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        assertThatThrownBy(() -> s.execute(queue(live)))
            .hasMessageContaining("psc:agent_run_cancel_not_ended");
        app.rollback();
        // A run that ended in an earlier transaction: refused (no historical runs).
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        assertThatThrownBy(() -> s.execute(queue(ended)))
            .hasMessageContaining("psc:agent_run_cancel_not_ended");
        app.rollback();
        // Another tenant's run, ended in this very transaction: invisible to the other tenant.
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        s.executeUpdate(
            "UPDATE psc.agent_run SET status = 'cancelled', ended_at = now(),"
                + " row_version = row_version + 1 WHERE id = '"
                + live.runId()
                + "'");
        s.execute("SELECT set_config('app.tenant_id', '" + second.tenant.id() + "', true)");
        assertThatThrownBy(() -> s.execute(queue(live)))
            .hasMessageContaining("psc:agent_run_cancel_not_ended");
        app.rollback();
        // Its own run, ended in this transaction: queued, claimed once and leased.
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        assertThat(
                s.executeUpdate(
                    "UPDATE psc.agent_run SET status = 'cancelled', ended_at = now(),"
                        + " row_version = row_version + 1 WHERE id = '"
                        + live.runId()
                        + "'"))
            .isEqualTo(1);
        try (ResultSet rs = s.executeQuery(queue(live))) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(1);
        }
      }
      app.commit();
    }
    assertThat(attempts(live.runId())).isEqualTo(1);
    assertThat(isDue(live.runId())).isFalse();
    settle(List.of(live.runId()), 1, List.of(), 1);
    assertThat(pending(live.runId())).isZero();
  }

  private static String queue(StartedRun run) {
    return "SELECT claim, generation FROM psc.queue_agent_run_cancel('"
        + run.runId()
        + "', '"
        + run.threadId()
        + "')";
  }

  @Test
  void aStartWhoseRunWasInterruptedMeanwhileIsNeitherCancelledNorQueued() {
    String assessment = first.createAssessment(first.manager);
    try {
      // The start reached the AI service, which interrupted the run, but its answer was lost: the
      // thread is resumable and must be left alone (security review V17 I2).
      runtime.observe(operation -> {
        if ("start".equals(operation)) {
          try {
            superuser(
                "UPDATE psc.agent_run SET status = 'interrupted' WHERE assessment_id = '"
                    + assessment
                    + "'");
          } catch (SQLException e) {
            throw new IllegalStateException(e);
          }
        }
      });
      runtime.failOn("start");
      assertThat(
              first
                  .manager
                  .browser()
                  .post(runsOf(assessment), "{\"graph\":\"reporting\"}", UUID.randomUUID(), true)
                  .statusCode())
          .isEqualTo(503);
    } finally {
      runtime.recover();
    }
    UUID run = runOf(assessment);
    assertThat(Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", run))
        .isEqualTo("interrupted");
    assertThat(runtime.cancelled(threadOf(run))).isFalse();
    assertThat(pending(run)).isZero();
    AgentToolSupport.cancelIfActive(first.manager, assessment, run);
  }

  private static String insert(UUID tenant, StartedRun run) {
    return "INSERT INTO psc.agent_run_pending_cancel (run_id, tenant_id, thread_id) VALUES ('"
        + run.runId()
        + "', '"
        + tenant
        + "', '"
        + run.threadId()
        + "')";
  }

  private static List<UUID> claim(Connection c) throws SQLException {
    List<UUID> ids = new ArrayList<>();
    try (PreparedStatement s =
            c.prepareStatement("SELECT run_id FROM psc.claim_agent_run_cancels(100)");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        ids.add(rs.getObject(1, UUID.class));
      }
    }
    return ids;
  }

  @Test
  void aCancelPastItsAttemptOrAgeLimitIsAbandonedAndAuditedInTheRunsTenant() throws Exception {
    StartedRun tooMany = start(first);
    StartedRun tooOld = start(second);
    pastDeadline(tooMany.runId());
    pastDeadline(tooOld.runId());
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      s.execute("SELECT run_id FROM psc.expire_agent_runs(100, false)");
    }
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET attempts = 8,"
            + " next_attempt_at = now() - interval '1 second' WHERE run_id = '"
            + tooMany.runId()
            + "'");
    superuser(
        "UPDATE psc.agent_run_pending_cancel SET created_at = now() - interval '7 hours',"
            + " next_attempt_at = now() - interval '1 second' WHERE run_id = '"
            + tooOld.runId()
            + "'");
    try (Connection c = Fixtures.asApp()) {
      assertThat(claim(c)).doesNotContain(tooMany.runId(), tooOld.runId());
    }
    for (StartedRun run : List.of(tooMany, tooOld)) {
      assertThat(pending(run.runId())).isZero();
      assertThat(runtime.cancelled(thread(run))).isFalse();
    }
    assertThat(abandonedIn(tooMany.runId())).isEqualTo(first.tenant.id());
    assertThat(abandonedIn(tooOld.runId())).isEqualTo(second.tenant.id());
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'agentRunCancelAbandoned'"
                    + " AND subject_id = ? AND outcome = 'failure' AND actor_user_id IS NULL"
                    + " AND details ->> 'claims' = '8' AND txid IS NOT NULL"
                    + " AND salt IS NOT NULL",
                tooMany.runId().toString()))
        .isEqualTo(1);
  }

  private static UUID abandonedIn(UUID runId) {
    return Fixtures.uuid(
        "SELECT tenant_id FROM psc.audit_event WHERE action = 'agentRunCancelAbandoned'"
            + " AND subject_id = ?",
        runId.toString());
  }

  @Test
  void theAppRoleReachesTheQueueOnlyThroughTheFunctions() throws Exception {
    StartedRun run = start(first);
    try {
      runtime.failOn("cancel");
      pastDeadline(run.runId());
      expiry.expire();
      await(() -> pending(run.runId()) == 1);
    } finally {
      runtime.recover();
    }
    assertThat(pending(run.runId())).isEqualTo(1);
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      try (Statement s = app.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        // No privilege beyond inserting run, tenant and thread (V17), even in the run's own tenant.
        for (String sql :
            List.of(
                "SELECT count(*) FROM psc.agent_run_pending_cancel",
                "DELETE FROM psc.agent_run_pending_cancel",
                "UPDATE psc.agent_run_pending_cancel SET attempts = 0",
                "INSERT INTO psc.agent_run_pending_cancel (run_id, tenant_id, thread_id, attempts)"
                    + " VALUES (gen_random_uuid(), '"
                    + first.tenant.id()
                    + "', gen_random_uuid(), 0)")) {
          assertThatThrownBy(() -> s.execute(sql)).hasMessageContaining("permission denied");
          app.rollback();
          s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        }
      }
      app.rollback();
    }
    // Only psc_app (and the owner) may call the functions; not PUBLIC.
    for (String function :
        List.of(
            "psc.claim_agent_run_cancels(integer)",
            "psc.settle_agent_run_cancels(uuid[], integer[], uuid[], uuid[], integer[], uuid[],"
                + " uuid[], integer[], uuid[])",
            "psc.end_lost_agent_runs(integer)",
            "psc.queue_agent_run_cancel(uuid, uuid)",
            "psc.check_agent_run_stop(uuid)",
            "psc.return_agent_run_to_lost(uuid, integer)")) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM pg_roles r WHERE r.rolname NOT IN ('psc_app', 'psc_owner')"
                      + " AND NOT r.rolsuper AND has_function_privilege(r.oid, ?, 'EXECUTE')",
                  function))
          .isZero();
    }
    // The queue is under FORCE RLS like every tenant table.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM pg_class WHERE oid = 'psc.agent_run_pending_cancel'::regclass"
                    + " AND relrowsecurity AND relforcerowsecurity"))
        .isEqualTo(1);
    // The owner policies of the queue do not widen the owner's reach on agent_run (V15 only).
    try (Connection owner = Fixtures.asOwner();
        Statement s = owner.createStatement()) {
      assertThat(
              s.executeUpdate(
                  "UPDATE psc.agent_run SET row_version = row_version WHERE id = '"
                      + run.runId()
                      + "'"))
          .isZero();
    }
    due(run.runId());
    expiry.expire();
    await(() -> pending(run.runId()) == 0);
    assertThat(pending(run.runId())).isZero();
  }
}
