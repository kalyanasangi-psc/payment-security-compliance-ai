package com.psc.core.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.internal.AgentRunExpiry;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Expired;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Increment 1.5d: runs still running after their segment deadline are failed and audited in their
 * own tenant by {@code expire_agent_runs} (V15), exactly once however many sweeps run, and the AI
 * service is asked to cancel their threads after commit; a start the AI service refuses with 409
 * fails the run and is audited as a conflict.
 *
 * <p>The application's own scheduled sweep may run while a test is in progress; the assertions hold
 * whichever sweep ends a run.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentRunExpiryTest extends ToolListenerIntegrationTest {

  @Value("${local.server.port}")
  private int port;

  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private AgentRunExpiry expiry;

  private AssessmentWorld first;
  private AssessmentWorld second;

  @BeforeAll
  void setUp() throws Exception {
    first = new AssessmentWorld(port, Files.createTempDirectory("psc-expiry-packs-1"), "sds-1");
    second = new AssessmentWorld(port, Files.createTempDirectory("psc-expiry-packs-2"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AgentToolSupport.AI));
  }

  private StartedRun start(AssessmentWorld world) {
    String assessment = world.createAssessment(world.manager);
    return AgentToolSupport.start(runtime, world.manager, assessment, "reporting", null);
  }

  /**
   * Moves a run's segment into the past (fixture only: as the superuser with triggers off for this
   * session, since the V13 trigger rightly refuses any change of the segment).
   */
  private static void pastDeadline(UUID runId) throws SQLException {
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.agent_run SET segment_started_at = now() - interval '40 minutes',"
              + " segment_ends_at = now() - interval '10 minutes' WHERE id = '"
              + runId
              + "'");
    }
  }

  /** A scheduled sweep that took the runs may still be sending its cancels: wait briefly. */
  private static void awaitCancels(List<String> calls, int expected) throws InterruptedException {
    for (int i = 0; i < 200 && calls.stream().filter("cancel"::equals).count() < expected; i++) {
      Thread.sleep(25);
    }
  }

  private static String status(UUID runId) {
    return Fixtures.text("SELECT status FROM psc.agent_run WHERE id = ?", runId);
  }

  private static long expiredAudits(UUID runId) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE action = 'agentRunExpired' AND subject_id = ?",
        runId.toString());
  }

  @Test
  void anExpiredRunIsFailedAuditedInItsTenantAndCancelledOutsideATransaction() throws Exception {
    StartedRun expiredA = start(first);
    StartedRun expiredB = start(second);
    StartedRun current = start(first);
    List<String> problems = new CopyOnWriteArrayList<>();
    List<String> calls = new CopyOnWriteArrayList<>();
    try {
      // Observed before the runs fall due, so the cancels of whichever sweep ends them (this call
      // or the application's own scheduled one, on its thread) are all checked (review 1.5d I5).
      runtime.observe(operation -> {
        calls.add(operation);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
          problems.add(operation + ": transaction active");
        }
      });
      pastDeadline(expiredA.runId());
      pastDeadline(expiredB.runId());
      List<Expired> ended = expiry.expire();
      // Only the two due runs, whichever sweep took them.
      assertThat(ended)
          .extracting(Expired::runId)
          .doesNotContain(current.runId())
          .allMatch(id -> id.equals(expiredA.runId()) || id.equals(expiredB.runId()));
      awaitCancels(calls, 2);
    } finally {
      runtime.recover();
    }
    // At least the two cancels were observed, none inside a transaction.
    assertThat(calls.stream().filter("cancel"::equals).count()).isGreaterThanOrEqualTo(2);
    for (StartedRun run : List.of(expiredA, expiredB)) {
      assertThat(status(run.runId())).isEqualTo("failed");
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.agent_run WHERE id = ? AND ended_at IS NOT NULL"
                      + " AND unreviewed_requirements IS NULL",
                  run.runId()))
          .isEqualTo(1);
      assertThat(expiredAudits(run.runId())).isEqualTo(1);
      // The audit row is in the run's own tenant, stamped like every other (V6).
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.audit_event e JOIN psc.agent_run r"
                      + " ON e.subject_id = r.id::text AND e.tenant_id = r.tenant_id"
                      + " WHERE e.action = 'agentRunExpired' AND e.outcome = 'success'"
                      + " AND e.actor_user_id IS NULL AND e.details ->> 'reason' = 'segment_deadline'"
                      + " AND e.details ->> 'threadId' = r.thread_id::text"
                      + " AND e.txid IS NOT NULL AND e.salt IS NOT NULL AND r.id = ?",
                  run.runId()))
          .isEqualTo(1);
      assertThat(runtime.cancelled(UUID.fromString(run.threadId()))).isTrue();
    }
    assertThat(
            Fixtures.uuid(
                "SELECT tenant_id FROM psc.audit_event WHERE action = 'agentRunExpired'"
                    + " AND subject_id = ?",
                expiredA.runId().toString()))
        .isEqualTo(first.tenant.id());
    assertThat(
            Fixtures.uuid(
                "SELECT tenant_id FROM psc.audit_event WHERE action = 'agentRunExpired'"
                    + " AND subject_id = ?",
                expiredB.runId().toString()))
        .isEqualTo(second.tenant.id());
    assertThat(problems).isEmpty();

    // A run before its deadline is untouched: still running, not audited, not cancelled.
    assertThat(status(current.runId())).isEqualTo("running");
    assertThat(expiredAudits(current.runId())).isZero();
    assertThat(runtime.cancelled(UUID.fromString(current.threadId()))).isFalse();
    AgentToolSupport.cancelIfActive(
        first.manager,
        Fixtures.text(
            "SELECT assessment_id::text FROM psc.agent_run WHERE id = ?", current.runId()),
        current.runId());
  }

  @Test
  void concurrentSweepsFailEachRunExactlyOnce() throws Exception {
    List<UUID> due = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      StartedRun run = start(i == 1 ? second : first);
      pastDeadline(run.runId());
      due.add(run.runId());
    }
    List<UUID> byFirst = new ArrayList<>();
    List<UUID> bySecond = new ArrayList<>();
    try (Connection one = Fixtures.asApp();
        Connection two = Fixtures.asApp()) {
      one.setAutoCommit(false);
      two.setAutoCommit(false);
      // The first sweep holds its rows; the second skips them instead of waiting or repeating them.
      byFirst.addAll(sweep(one));
      bySecond.addAll(sweep(two));
      one.commit();
      two.commit();
    }
    // While the first sweep's transaction is open, the second gets none of the due runs.
    assertThat(bySecond).noneMatch(due::contains);
    assertThat(bySecond).noneMatch(byFirst::contains);
    for (UUID run : due) {
      assertThat(status(run)).isEqualTo("failed");
      assertThat(expiredAudits(run)).isEqualTo(1);
    }
    // A later sweep finds nothing more to do for them.
    try (Connection three = Fixtures.asApp()) {
      assertThat(sweep(three)).noneMatch(due::contains);
    }
  }

  private static List<UUID> sweep(Connection c) throws SQLException {
    List<UUID> ids = new ArrayList<>();
    try (PreparedStatement s =
            c.prepareStatement("SELECT run_id FROM psc.expire_agent_runs(100, false)");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        ids.add(rs.getObject(1, UUID.class));
      }
    }
    return ids;
  }

  @Test
  void anExpiredRunStaysEndedAndTheAppRoleCannotEndRunsOutsideItsTenant() throws Exception {
    StartedRun expired = start(first);
    StartedRun live = start(second);
    pastDeadline(expired.runId());
    expiry.expire();
    assertThat(status(expired.runId())).isEqualTo("failed");

    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      // In its own tenant the app role still cannot reopen or rewrite an ended run (V13 trigger).
      try (Statement s = app.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        assertThatThrownBy(() ->
                s.executeUpdate(
                    "UPDATE psc.agent_run SET status = 'running', ended_at = NULL"
                        + " WHERE id = '"
                        + expired.runId()
                        + "'"))
            .hasMessageContaining("psc:agent_run_ended");
      }
      app.rollback();
      // Without a tenant, or in another tenant, it sees and changes no run at all (FORCE RLS):
      // only the definer function crosses tenants, and only for runs past their deadline.
      try (Statement s = app.createStatement()) {
        assertThat(
                s.executeUpdate(
                    "UPDATE psc.agent_run SET status = 'failed', ended_at = now()"
                        + " WHERE id = '"
                        + live.runId()
                        + "'"))
            .isZero();
        s.execute("SELECT set_config('app.tenant_id', '" + first.tenant.id() + "', true)");
        assertThat(
                s.executeUpdate(
                    "UPDATE psc.agent_run SET status = 'failed', ended_at = now()"
                        + " WHERE id = '"
                        + live.runId()
                        + "'"))
            .isZero();
      }
      app.rollback();
    }
    assertThat(status(live.runId())).isEqualTo("running");

    // The owner policies added for the function allow nothing but running -> failed.
    try (Connection owner = Fixtures.asOwner();
        Statement s = owner.createStatement()) {
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "UPDATE psc.agent_run SET status = 'cancelled', ended_at = now()"
                      + " WHERE id = '"
                      + live.runId()
                      + "'"))
          .hasMessageContaining("row-level security");
    }
    assertThat(status(live.runId())).isEqualTo("running");

    // Only psc_app may call the function; no other role, and not PUBLIC.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM pg_roles r WHERE r.rolname NOT IN ('psc_app', 'psc_owner')"
                    + " AND NOT r.rolsuper"
                    + " AND has_function_privilege(r.oid, 'psc.expire_agent_runs(integer, boolean)',"
                    + " 'EXECUTE')"))
        .isZero();
    AgentToolSupport.cancelIfActive(
        second.manager,
        Fixtures.text("SELECT assessment_id::text FROM psc.agent_run WHERE id = ?", live.runId()),
        live.runId());
  }

  @Test
  void onlyTheExpiryDefinerTouchesAgentRuns() {
    // The owner policies on agent_run reach every psc_owner definer: keep the set explicit.
    // record_scope_decision (V45) only names the column agent_run_id of a scope decision.
    assertThat(
            Fixtures.text(
                "SELECT coalesce(string_agg(p.proname, ',' ORDER BY p.proname), '') FROM pg_proc p"
                    + " JOIN pg_namespace n ON n.oid = p.pronamespace"
                    + " WHERE n.nspname = 'psc' AND p.prosecdef AND p.prosrc ~ 'agent_run'"))
        .isEqualTo(
            "check_agent_run_stop,claim_agent_run_cancels,end_lost_agent_runs,expire_agent_runs,"
                + "queue_agent_run_cancel,record_scope_decision,return_agent_run_to_lost,"
                + "settle_agent_run_cancels");
  }

  @Test
  void aStartTheRuntimeRefusesWith409FailsTheRunAndIsAuditedAsAConflict() {
    String assessment = first.createAssessment(first.manager);
    String runs = "/api/v1/assessments/" + assessment + "/agent-runs";
    try {
      runtime.conflictOn("start");
      HttpResponse<String> refused =
          first.manager.browser().post(runs, "{\"graph\":\"reporting\"}", UUID.randomUUID(), true);
      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(503);
    } finally {
      runtime.recover();
    }
    UUID runId =
        Fixtures.uuid("SELECT id FROM psc.agent_run WHERE assessment_id = ?::uuid", assessment);
    assertThat(status(runId)).isEqualTo("failed");
    assertThat(
            Fixtures.text(
                "SELECT string_agg(details ->> 'reason', ',') FROM psc.audit_event"
                    + " WHERE action = 'startAgentRun' AND outcome = 'failure' AND subject_id = ?",
                runId.toString()))
        .isEqualTo("runtime_conflict");
    // The compensating cancel was still sent (no retry of the start).
    UUID thread = Fixtures.uuid("SELECT thread_id FROM psc.agent_run WHERE id = ?", runId);
    assertThat(runtime.cancelled(thread)).isTrue();
  }
}
