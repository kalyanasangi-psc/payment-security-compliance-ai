package com.psc.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

/**
 * V11 enforced in the database, as the runtime role psc_app: one-time stage transitions, immutable
 * versions and mappings, RLS on all four evidence tables, and the tenant-only lookup function.
 */
class EvidenceDatabaseTest extends IntegrationTest {

  private static final List<String> TABLES =
      List.of("evidence_upload", "evidence_record", "evidence_version", "evidence_mapping");

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private UUID created;
  private UUID accepted;
  private UUID evidenceId;
  private UUID parsed;
  private String assessmentId;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    created = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    accepted = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    evidenceId = EvidenceFlow.accept(intake, world.tenant.id(), accepted);
    parsed = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    EvidenceFlow.toParsed(intake, parsed);
  }

  /** Runs {@code sql} as psc_app in the world's tenant and returns the error message, if any. */
  private String refusal(String sql) throws SQLException {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + world.tenant.id() + "', true)");
        s.execute(sql);
        return null;
      } catch (SQLException e) {
        return e.getMessage();
      } finally {
        c.rollback();
      }
    }
  }

  @Test
  void theAppRoleCannotSkipStagesOrChangeTerminalUploadsVersionsOrMappings() throws Exception {
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'scanned', scanned_at = now(),"
                    + " scanner_version = 'x' WHERE id = '"
                    + created
                    + "'"))
        .contains("psc:upload_stage_order");
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = 'late' WHERE id = '"
                    + accepted
                    + "'"))
        .contains("psc:upload_terminal");
    // Identity columns are not even writable.
    assertThat(
            refusal("UPDATE psc.evidence_upload SET object_key = 'x' WHERE id = '" + created + "'"))
        .contains("permission denied");
    assertThat(refusal("UPDATE psc.evidence_version SET classification = 'public'"))
        .contains("permission denied");
    // Only the mapping of withdrawn shared evidence may go (V39); one of an own file never does.
    assertThat(refusal("DELETE FROM psc.evidence_mapping")).contains("psc:append_only");
    assertThat(refusal("DELETE FROM psc.evidence_upload")).contains("permission denied");
    // A record's version number only increases.
    assertThat(
            refusal(
                "UPDATE psc.evidence_record SET current_version_no = 1 WHERE id = '"
                    + evidenceId
                    + "'"))
        .contains("psc:evidence_record_immutable");
    // Even the owner's triggers refuse changes to versions and mappings.
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      for (String sql :
          List.of(
              "UPDATE psc.evidence_version SET classification = 'public'",
              "UPDATE psc.evidence_mapping SET requirement_id = requirement_id",
              "DELETE FROM psc.evidence_mapping")) {
        assertThatThrownBy(() -> s.executeUpdate(sql))
            .as(sql)
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("psc:append_only");
      }
    }
    assertThat(Fixtures.text("SELECT stage FROM psc.evidence_upload WHERE id = ?", accepted))
        .isEqualTo("accepted");
  }

  /** Forged rows written directly as psc_app are refused (review 1.5b M1, L4, L7). */
  @Test
  void forgedUploadsVersionsMappingsAndAcceptancesAreRefused() throws Exception {
    UUID tenant = world.tenant.id();
    String version =
        Fixtures.text(
            "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid",
            assessmentId);
    String user = world.manager.userId().toString();
    UUID id = UUID.randomUUID();
    String columns =
        "INSERT INTO psc.evidence_upload (id, tenant_id, assessment_id, version_id,"
            + " requirement_ids, uploaded_by, file_name, content_type, size_bytes, object_key,"
            + " stage";
    String values =
        " VALUES ('"
            + id
            + "', '"
            + tenant
            + "', '"
            + assessmentId
            + "', '"
            + version
            + "', '{SDS-1.1}', '"
            + user
            + "', 'f.pdf', 'application/pdf', 10, '";
    // (a) An upload starts at created, without stage results; result columns are not granted.
    assertThat(refusal(columns + ")" + values + tenant + "/" + id + "/k', 'accepted')"))
        .contains("psc:upload_stage_order");
    assertThat(
            refusal(
                columns + ", received_at)" + values + tenant + "/" + id + "/k', 'created', now())"))
        .contains("permission denied");
    // (e) The quarantine key lies under the upload's own tenant and id.
    assertThat(refusal(columns + ")" + values + UUID.randomUUID() + "/" + id + "/k', 'created')"))
        .contains("violates check constraint");
    // (L7) The version belongs to the assessment.
    String otherAssessment = world.createAssessment(world.manager);
    assertThat(
            refusal(
                columns
                    + ")"
                    + values.replace(assessmentId, otherAssessment)
                    + tenant
                    + "/"
                    + id
                    + "/k', 'created')"))
        .contains("foreign key");

    UUID record = UUID.randomUUID();
    String newRecord =
        "INSERT INTO psc.evidence_record (id, tenant_id, assessment_id, current_version_no)"
            + " VALUES ('"
            + record
            + "', '"
            + tenant
            + "', '"
            + assessmentId
            + "', 1); ";
    String hash = EvidenceFlow.sha256("forged");
    java.util.function.BiFunction<UUID, String, String> newVersion =
        (upload, key) ->
            "INSERT INTO psc.evidence_version (id, tenant_id, evidence_id, version_no, upload_id,"
                + " object_key, integrity_sha256, classification, trust_level, collection_method,"
                + " provenance) VALUES ('"
                + UUID.randomUUID()
                + "', '"
                + tenant
                + "', '"
                + record
                + "', 1, '"
                + upload
                + "', '"
                + key
                + "', '"
                + hash
                + "', 'internal',"
                + " 'T2_manual_upload', 'manual_upload',"
                // The upload's own intermediate hash (V12), so each case below reaches the check
                // it is about.
                + " '{\"pipeline\": {\"intermediateSha256\": \""
                + EvidenceFlow.intermediate(upload)
                + "\"}}')";
    // (b) A version needs a parsed upload.
    assertThat(refusal(newRecord + newVersion.apply(created, tenant + "/" + created + "/x")))
        .contains("psc:evidence_upload_mismatch");
    // (e) Its key lies under the upload; (L4) it is never the quarantine object.
    assertThat(refusal(newRecord + newVersion.apply(parsed, tenant + "/" + created + "/x")))
        .contains("violates check constraint");
    String quarantine =
        Fixtures.text("SELECT object_key FROM psc.evidence_upload WHERE id = ?", parsed);
    assertThat(refusal(newRecord + newVersion.apply(parsed, quarantine)))
        .contains("psc:evidence_upload_mismatch");
    // More trust than a manual upload needs a collection job (V35).
    assertThat(
            refusal(
                newRecord
                    + newVersion
                        .apply(parsed, tenant + "/" + parsed + "/cleaned")
                        .replace("T2_manual_upload", "T4_direct_system_api")))
        .contains("psc:evidence_origin");
    // (d) An upload becomes accepted only with its own evidence version.
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'accepted', accepted_at = now(),"
                    + " dlp_ruleset_version = '1.0.0', evidence_id = '"
                    + evidenceId
                    + "' WHERE id = '"
                    + parsed
                    + "'"))
        .contains("psc:evidence_upload_mismatch");
    // (c) Mappings only to the upload's pinned version and requested requirements.
    String acceptedVersion =
        Fixtures.text("SELECT id::text FROM psc.evidence_version WHERE upload_id = ?", accepted);
    assertThat(
            refusal(
                "INSERT INTO psc.evidence_mapping (id, tenant_id, evidence_version_id, version_id,"
                    + " requirement_id) VALUES ('"
                    + UUID.randomUUID()
                    + "', '"
                    + tenant
                    + "', '"
                    + acceptedVersion
                    + "', '"
                    + version
                    + "', 'SDS-1.2')"))
        .contains("psc:evidence_upload_mismatch");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_mapping WHERE evidence_version_id = ?::uuid",
                acceptedVersion))
        .isEqualTo(1);
  }

  /**
   * V12, as psc_app: the parser's intermediate hash is written once with the parse, never changed
   * by a later transition, and binds acceptance (security review L1, L2).
   */
  @Test
  void theIntermediateHashIsWrittenOnceAndBindsAcceptance() throws Exception {
    UUID tenant = world.tenant.id();
    String other = EvidenceFlow.sha256("rewritten-intermediate");
    // V11 allows parsed -> failed and parsed -> rejected at dlp; V12 refuses them when they also
    // change the hash. "psc:" (not "permission denied") also shows psc_app holds the column grant.
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = 'timeout', intermediate_sha256 = '"
                    + other
                    + "' WHERE id = '"
                    + parsed
                    + "'"))
        .contains("psc:upload_stage_order");
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'rejected', rejected_at = now(),"
                    + " rejection_stage = 'dlp', rejection_reason = 'x', original_sha256 ="
                    + " received_sha256, file_name = NULL, intermediate_sha256 = '"
                    + other
                    + "' WHERE id = '"
                    + parsed
                    + "'"))
        .contains("psc:upload_stage_order");
    // Without a hash change both transitions are allowed.
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = 'timeout' WHERE id = '"
                    + parsed
                    + "'"))
        .isNull();

    // A version must record the upload's intermediate hash as its DLP input.
    UUID record = UUID.randomUUID();
    String newRecord =
        "INSERT INTO psc.evidence_record (id, tenant_id, assessment_id, current_version_no)"
            + " VALUES ('"
            + record
            + "', '"
            + tenant
            + "', '"
            + assessmentId
            + "', 1); ";
    java.util.function.Function<String, String> newVersion =
        provenance ->
            newRecord
                + "INSERT INTO psc.evidence_version (id, tenant_id, evidence_id, version_no,"
                + " upload_id, object_key, integrity_sha256, classification, trust_level,"
                + " collection_method, provenance) VALUES ('"
                + UUID.randomUUID()
                + "', '"
                + tenant
                + "', '"
                + record
                + "', 1, '"
                + parsed
                + "', '"
                + tenant
                + "/"
                + parsed
                + "/cleaned', '"
                + EvidenceFlow.sha256("forged-cleaned")
                + "', 'internal', 'T2_manual_upload', 'manual_upload', '"
                + provenance
                + "')";
    assertThat(refusal(newVersion.apply("{}"))).contains("psc:evidence_upload_mismatch");
    assertThat(
            refusal(
                newVersion.apply("{\"pipeline\": {\"intermediateSha256\": \"" + other + "\"}}")))
        .contains("psc:evidence_upload_mismatch");
    assertThat(
            refusal(
                newVersion.apply(
                    "{\"pipeline\": {\"intermediateSha256\": \""
                        + EvidenceFlow.intermediate(parsed)
                        + "\"}}")))
        .isNull();

    // Rejected at dlp and failed keep the recorded hash.
    UUID toFail = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    EvidenceFlow.toParsed(intake, toFail);
    intake.failed(toFail, EvidenceIntake.RejectionStage.DLP, "dlp_timeout", false);
    UUID toReject = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    EvidenceFlow.toParsed(intake, toReject);
    intake.rejected(toReject, EvidenceIntake.RejectionStage.DLP, "prohibited_content", null);
    for (UUID kept : List.of(toFail, toReject)) {
      assertThat(
              Fixtures.text(
                  "SELECT intermediate_sha256 FROM psc.evidence_upload WHERE id = ?", kept))
          .isEqualTo(EvidenceFlow.intermediate(kept));
    }
  }

  /**
   * An upload parsed before V12 has no intermediate hash: it is never accepted (intake and
   * database), but can still fail. Such a row cannot be made through the guarded paths, so the test
   * clears the hash with triggers off for its one statement (superuser, replica role).
   */
  @Test
  void anUploadParsedBeforeV12IsNeverAccepted() throws Exception {
    UUID legacy = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    EvidenceFlow.toParsed(intake, legacy);
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      s.execute("SET session_replication_role = replica");
      s.execute(
          "UPDATE psc.evidence_upload SET intermediate_sha256 = NULL WHERE id = '" + legacy + "'");
    }
    assertThatThrownBy(
            () -> intake.accepted(legacy, EvidenceFlow.cleaned(world.tenant.id(), legacy)))
        .isInstanceOfSatisfying(
            EvidenceIntake.Refused.class,
            e -> assertThat(e.code()).isEqualTo("INTERMEDIATE_HASH_MISSING"));
    // The database refuses a version for it whatever it records.
    UUID record = UUID.randomUUID();
    assertThat(
            refusal(
                "INSERT INTO psc.evidence_record (id, tenant_id, assessment_id,"
                    + " current_version_no) VALUES ('"
                    + record
                    + "', '"
                    + world.tenant.id()
                    + "', '"
                    + assessmentId
                    + "', 1); INSERT INTO psc.evidence_version (id, tenant_id, evidence_id,"
                    + " version_no, upload_id, object_key, integrity_sha256, classification,"
                    + " trust_level, collection_method, provenance) VALUES ('"
                    + UUID.randomUUID()
                    + "', '"
                    + world.tenant.id()
                    + "', '"
                    + record
                    + "', 1, '"
                    + legacy
                    + "', '"
                    + world.tenant.id()
                    + "/"
                    + legacy
                    + "/cleaned', '"
                    + EvidenceFlow.sha256("forged-cleaned")
                    + "', 'internal', 'T2_manual_upload', 'manual_upload',"
                    + " '{\"pipeline\": {\"intermediateSha256\": null}}')"))
        .contains("psc:evidence_upload_mismatch");
    assertThat(
            intake
                .failed(legacy, EvidenceIntake.RejectionStage.DLP, "dlp_input_unverifiable", false)
                .stage())
        .isEqualTo("failed");
  }

  /** Terminal stages write only their own columns (re-review item 2). */
  @Test
  void terminalStagesWriteOnlyTheirOwnColumns() throws Exception {
    String hash = EvidenceFlow.sha256("forged-terminal");
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = 'x', received_at = now(), received_sha256 = '"
                    + hash
                    + "', received_size_bytes = 10 WHERE id = '"
                    + created
                    + "'"))
        .contains("psc:upload_stage_order");
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'rejected', rejected_at = now(),"
                    + " rejection_stage = 'dlp', rejection_reason = 'x', original_sha256 = '"
                    + hash
                    + "', file_name = NULL, dlp_ruleset_version = '1.0.0' WHERE id = '"
                    + parsed
                    + "'"))
        .contains("psc:upload_stage_order");
    // The legitimate terminal writes still work.
    assertThat(
            refusal(
                "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = 'x' WHERE id = '"
                    + created
                    + "'"))
        .isNull();
  }

  /** A record always points at an existing version, numbered from 1 without gaps (item 3). */
  @Test
  void recordsPointAtExistingVersions() throws Exception {
    UUID tenant = world.tenant.id();
    UUID record = UUID.randomUUID();
    String insert =
        "INSERT INTO psc.evidence_record (id, tenant_id, assessment_id, current_version_no)"
            + " VALUES ('"
            + record
            + "', '"
            + tenant
            + "', '"
            + assessmentId
            + "', ";
    assertThat(refusal(insert + "2)")).contains("psc:evidence_record_immutable");
    assertThat(refusal("SET CONSTRAINTS ALL IMMEDIATE; " + insert + "1)"))
        .contains("psc:evidence_record_without_version");
    assertThat(
            refusal(
                "SET CONSTRAINTS ALL IMMEDIATE; UPDATE psc.evidence_record"
                    + " SET current_version_no = 2 WHERE id = '"
                    + evidenceId
                    + "'"))
        .contains("psc:evidence_record_without_version");
    assertThat(
            refusal(
                "INSERT INTO psc.evidence_version (id, tenant_id, evidence_id, version_no,"
                    + " upload_id, object_key, integrity_sha256, classification, trust_level,"
                    + " collection_method, provenance) VALUES ('"
                    + UUID.randomUUID()
                    + "', '"
                    + tenant
                    + "', '"
                    + evidenceId
                    + "', 3, '"
                    + parsed
                    + "', '"
                    + tenant
                    + "/"
                    + parsed
                    + "/x', '"
                    + EvidenceFlow.sha256("gap")
                    + "', 'internal',"
                    + " 'T2_manual_upload', 'manual_upload', '{}')"))
        .contains("psc:evidence_record_immutable");
  }

  // Release gate 1 (multi-tenant isolation) evidence.

  @ReleaseGate(1)
  @Test
  void everyEvidenceTableIsIsolatedByTenant() throws Exception {
    for (String tenant : List.of(world.tenant.id().toString(), UUID.randomUUID().toString(), "")) {
      try (Connection c = Fixtures.asApp()) {
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
          s.execute("SELECT set_config('app.tenant_id', '" + tenant + "', true)");
          for (String table : TABLES) {
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM psc." + table)) {
              rs.next();
              if (tenant.equals(world.tenant.id().toString())) {
                assertThat(rs.getLong(1)).as(table).isPositive();
              } else {
                assertThat(rs.getLong(1)).as(table + " in " + tenant).isZero();
              }
            }
          }
        }
        c.rollback();
      }
    }
  }

  @Test
  void theLookupFunctionReturnsOnlyTheTenant() throws Exception {
    Fixtures.Tenant suspended = world.tenant;
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      // No tenant bound: the function still answers, with the tenant id only.
      try (ResultSet rs =
          s.executeQuery("SELECT * FROM psc.evidence_upload_tenant('" + created + "')")) {
        assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
        rs.next();
        assertThat(rs.getObject(1, UUID.class)).isEqualTo(world.tenant.id());
      }
      try (ResultSet rs =
          s.executeQuery("SELECT psc.evidence_upload_tenant('" + UUID.randomUUID() + "')")) {
        rs.next();
        assertThat(rs.getObject(1)).isNull();
      }
    }
    assertThat(
            Fixtures.text(
                "SELECT format_type(prorettype, NULL) || '|' || proretset FROM pg_proc"
                    + " WHERE proname = 'evidence_upload_tenant'"))
        .isEqualTo("uuid|false");
    // Not for a tenant that is not active (review 1.5b L2).
    Fixtures.suspend(suspended);
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("SELECT psc.evidence_upload_tenant('" + created + "')")) {
      rs.next();
      assertThat(rs.getObject(1)).isNull();
    }
  }
}
