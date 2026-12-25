package com.psc.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.config.ScheduledTaskHolder;

/**
 * The sweep for stuck uploads in the database (V25, ADR-0010 amendment 10), called as the runtime
 * role: what fails after 12 hours, what is handed out after 13, and what counts as deleted.
 *
 * <p>The application's own expiry job runs every minute meanwhile; assertions on {@code
 * fail_overdue_uploads} hold whichever of the two takes an upload.
 */
class UploadSweepTest extends IntegrationTest {

  private static final String CERTIFICATE = "ab".repeat(32);

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @Autowired private ScheduledTaskHolder scheduled;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;

  @BeforeEach
  void setUp() throws Exception {
    // Uploads of other tests in this database must not fill the batches.
    fixture(
        "UPDATE psc.evidence_upload_cleanup SET attempts = 1, last_attempt_at = now(),"
            + " cleaned_at = now() WHERE cleaned_at IS NULL");
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
  }

  /** As the superuser with triggers off: the V11 trigger rightly refuses to move creation times. */
  private static void fixture(String sql) throws SQLException {
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(sql);
    }
  }

  private static void age(UUID upload, String interval) throws SQLException {
    fixture(
        "UPDATE psc.evidence_upload SET created_at = now() - interval '"
            + interval
            + "' WHERE id = '"
            + upload
            + "'; UPDATE psc.evidence_upload_cleanup SET uploaded_at ="
            + " now() - interval '"
            + interval
            + "' WHERE upload_id = '"
            + upload
            + "'");
  }

  private UUID upload() {
    return EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
  }

  private static String stage(UUID upload) {
    return Fixtures.text(
        "SELECT stage || '|' || coalesce(failure_reason, '-') FROM psc.evidence_upload WHERE id = ?",
        upload);
  }

  /** Runs one function as psc_app, with no tenant bound, and returns the first column. */
  private static List<String> call(String sql) throws SQLException {
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      List<String> rows = new ArrayList<>();
      while (rs.next()) {
        rows.add(rs.getString(1));
      }
      return rows;
    }
  }

  private static void expire() throws SQLException {
    call("SELECT upload_id FROM psc.fail_overdue_uploads(1000)");
  }

  private static List<String> claim(int batch) throws SQLException {
    return call("SELECT upload_id FROM psc.claim_upload_cleanups(" + batch + ")");
  }

  private static String complete(UUID upload) throws SQLException {
    return call("SELECT psc.complete_upload_cleanup('" + upload + "', '" + CERTIFICATE + "')")
        .getFirst();
  }

  private static long audits(UUID upload, String action, String detail) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event e JOIN psc.evidence_upload u"
            + " ON e.subject_id = u.id::text AND e.tenant_id = u.tenant_id"
            + " WHERE u.id = ? AND e.action = ? AND e.outcome = 'success' AND e.details::text LIKE ?",
        upload,
        action,
        "%" + detail + "%");
  }

  @Test
  void uploadsWithoutAnOutcomeFailAfterTwelveHoursWhateverTheirStage() throws Exception {
    Map<String, UUID> uploads = new HashMap<>();
    for (String stage : List.of("created", "received", "scanned", "parsed")) {
      UUID id = upload();
      uploads.put(stage, id);
      String hash = EvidenceFlow.sha256("synthetic-original-" + id);
      if (!"created".equals(stage)) {
        intake.received(id, hash, EvidenceFlow.SIZE);
      }
      if ("scanned".equals(stage) || "parsed".equals(stage)) {
        intake.scanned(id, "scanner-1.0.0", EvidenceIntake.Verdict.CLEAN, null);
      }
      if ("parsed".equals(stage)) {
        intake.parsed(id, "parser-1.0.0", EvidenceFlow.intermediate(id), hash);
      }
      age(id, "11 hours 59 minutes");
    }
    UUID accepted = upload();
    EvidenceFlow.accept(intake, world.tenant.id(), accepted);
    age(accepted, "20 hours");
    expire();
    uploads.forEach((stage, id) -> assertThat(stage(id)).isEqualTo(stage + "|-"));

    for (UUID id : uploads.values()) {
      age(id, "12 hours");
    }
    expire();
    expire();
    uploads.forEach((stage, id) -> {
      String reason = "created".equals(stage) ? "not_received_in_time" : "not_finished_in_time";
      assertThat(stage(id)).as(stage).isEqualTo("failed|" + reason);
      assertThat(audits(id, "evidenceUploadFailed", "\"lastStage\": \"" + stage + "\""))
          .as(stage)
          .isEqualTo(1);
    });
    assertThat(stage(accepted)).isEqualTo("accepted|-");
    // The user sees it, and a late stage report finds a finished upload.
    assertThat(EvidenceFlow.status(world.manager, uploads.get("parsed")).path("stage").asString())
        .isEqualTo("failed");
    assertThatThrownBy(() ->
            intake.accepted(
                uploads.get("parsed"),
                EvidenceFlow.cleaned(world.tenant.id(), uploads.get("parsed"))))
        .hasMessageContaining("UPLOAD_TERMINAL");
  }

  /** The jobs run by themselves: without them nothing fails at 12 hours and alarm D-13 is blind. */
  @Test
  void theExpiryAndTheMeasurementAreScheduled() {
    assertThat(
            scheduled.getScheduledTasks().stream().map(task -> task.getTask().toString()).toList())
        .anyMatch(task -> task.endsWith("UploadExpiry.expire"))
        .anyMatch(task -> task.endsWith("UploadExpiry.measure"));
  }

  @Test
  void aStageReportingRightNowIsNotDisturbed() throws Exception {
    UUID id = upload();
    age(id, "13 hours");
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SELECT 1 FROM psc.evidence_upload WHERE id = '" + id + "' FOR UPDATE");
      expire(); // returns at once: the row is skipped
      assertThat(stage(id)).isEqualTo("created|-");
      c.rollback();
    }
    expire();
    assertThat(stage(id)).startsWith("failed|");
  }

  @Test
  void finishedUploadsAreHandedOutAfterThirteenHoursUntilTheyAreConfirmed() throws Exception {
    UUID failed = upload();
    age(failed, "12 hours 59 minutes");
    expire();
    UUID accepted = upload();
    EvidenceFlow.accept(intake, world.tenant.id(), accepted);
    age(accepted, "14 hours");
    UUID early = upload();
    assertThat(claim(100)).containsExactly(accepted.toString());
    assertThat(complete(failed)).isEqualTo("CLEANUP_NOT_CLAIMED");
    assertThat(complete(early)).isEqualTo("CLEANUP_NOT_CLAIMED");
    assertThat(complete(UUID.randomUUID())).isEqualTo("UNKNOWN_UPLOAD");

    // Unconfirmed: again after ten minutes, behind those never tried, however long they waited.
    age(failed, "13 hours");
    assertThat(claim(100)).containsExactly(failed.toString());
    assertThat(claim(100)).isEmpty();
    UUID untried = upload();
    age(untried, "13 hours");
    expire();
    fixture(
        "UPDATE psc.evidence_upload_cleanup SET last_attempt_at = now() - interval '11 minutes'"
            + " WHERE upload_id = '"
            + accepted
            + "'");
    fixture(
        "UPDATE psc.evidence_upload_cleanup SET last_attempt_at = now() - interval '10 minutes'"
            + " WHERE upload_id = '"
            + failed
            + "'");
    assertThat(claim(1)).containsExactly(untried.toString());
    assertThat(claim(1)).containsExactly(accepted.toString());
    assertThat(claim(1)).containsExactly(failed.toString());

    assertThat(complete(accepted)).isEqualTo("cleaned");
    assertThat(complete(accepted)).isEqualTo("unchanged");
    assertThat(audits(accepted, "evidenceUploadCleaned", CERTIFICATE)).isEqualTo(1);
    fixture(
        "UPDATE psc.evidence_upload_cleanup SET last_attempt_at = now() - interval '1 hour'"
            + " WHERE last_attempt_at IS NOT NULL");
    assertThat(claim(100)).containsExactlyInAnyOrder(untried.toString(), failed.toString());
  }

  /** An upload without an outcome keeps its files, even if the expiry job stands still. */
  @Test
  void anUnfinishedUploadIsNeverHandedOut() throws Exception {
    UUID id = upload();
    // Only the clean-up's clock: the application's own job must not fail the upload meanwhile.
    fixture(
        "UPDATE psc.evidence_upload_cleanup SET uploaded_at = now() - interval '30 hours'"
            + " WHERE upload_id = '"
            + id
            + "'");
    assertThat(claim(100)).isEmpty();
    assertThat(stage(id)).isEqualTo("created|-");
  }

  @Test
  void twoSweepersNeverGetTheSameUpload() throws Exception {
    UUID one = upload();
    UUID two = upload();
    age(one, "15 hours");
    age(two, "14 hours");
    expire();
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      try (ResultSet rs = s.executeQuery("SELECT upload_id FROM psc.claim_upload_cleanups(1)")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString(1)).isEqualTo(one.toString());
      }
      assertThat(claim(100)).containsExactly(two.toString());
      c.commit();
    }
    assertThat(claim(100)).isEmpty();
  }

  @Test
  void suspendedTenantsAreIncluded() throws Exception {
    UUID id = upload();
    age(id, "13 hours");
    Fixtures.suspend(world.tenant);
    expire();
    assertThat(stage(id)).startsWith("failed|");
    assertThat(claim(100)).containsExactly(id.toString());
    assertThat(complete(id)).isEqualTo("cleaned");
  }

  @Test
  void theBacklogIsMeasuredUntilTheDeletionIsConfirmed() throws Exception {
    assertThat(call("SELECT due || '|' || oldest_age_seconds FROM psc.evidence_cleanup_backlog()"))
        .containsExactly("0|0");
    UUID id = upload();
    age(id, "21 hours");
    expire();
    String age =
        "SELECT due || '|' || floor(oldest_age_seconds / 3600)"
            + " FROM psc.evidence_cleanup_backlog()";
    assertThat(call(age)).containsExactly("1|21");
    claim(1);
    assertThat(call(age)).containsExactly("1|21");
    complete(id);
    assertThat(call(age)).containsExactly("0|0");
  }

  /** No new form for an old upload, or a file could arrive after its deletion. */
  @Test
  void anOldUploadGetsNoNewForm() throws Exception {
    UUID key = UUID.randomUUID();
    String body = EvidenceFlow.body(assessmentId, List.of("SDS-1.1"), EvidenceFlow.SIZE);
    HttpResponse<String> first =
        world.manager.browser().post("/api/v1/evidence/uploads", body, key, true);
    assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
    UUID id = UUID.fromString(Json.read(first.body()).path("uploadId").asString());
    age(id, "11 hours 59 minutes");
    assertThat(
            world.manager.browser().post("/api/v1/evidence/uploads", body, key, true).statusCode())
        .isEqualTo(201);
    age(id, "12 hours");
    HttpResponse<String> late =
        world.manager.browser().post("/api/v1/evidence/uploads", body, key, true);
    assertThat(late.statusCode()).isEqualTo(409);
    assertThat(Json.read(late.body()).path("code").asString()).isEqualTo("UPLOAD_NOT_AWAITING");
  }

  @Test
  @ReleaseGate(1)
  void theRuntimeRoleReachesTheTableOnlyThroughTheFunctions() throws Exception {
    UUID id = upload();
    for (String sql :
        List.of(
            "SELECT count(*) FROM psc.evidence_upload_cleanup",
            "UPDATE psc.evidence_upload_cleanup SET cleaned_at = now(), attempts = 1",
            "DELETE FROM psc.evidence_upload_cleanup",
            "INSERT INTO psc.evidence_upload_cleanup (upload_id, tenant_id, uploaded_at) VALUES ('"
                + id
                + "', '"
                + world.tenant.id()
                + "', now())")) {
      try (Connection c = Fixtures.asApp();
          Statement s = c.createStatement()) {
        assertThatThrownBy(() -> s.execute(sql)).as(sql).hasMessageContaining("permission denied");
      }
    }
    // The owner's policy fails overdue uploads only, whoever writes such a definer later.
    try (Connection c = Fixtures.asOwner();
        Statement s = c.createStatement()) {
      assertThat(
              s.executeUpdate(
                  "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                      + " failure_reason = 'x' WHERE id = '"
                      + id
                      + "'"))
          .isZero();
    }
    assertThatThrownBy(
            () -> call("SELECT psc.complete_upload_cleanup('" + id + "', 'not-a-fingerprint')"))
        .hasMessageContaining("psc:invalid_certificate_fingerprint");
  }
}
