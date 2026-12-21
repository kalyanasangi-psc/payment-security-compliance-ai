package com.psc.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.evidence.EvidenceIntake.DlpOutcome;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Containers;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Release gate 7, first half (V24): every evidence version carries its mandatory provenance.
 * Evidence is accepted through the intake (a clean and a redacted outcome), then the provenance
 * verifier runs as {@code psc_provenance_verifier} over every version in the database, from every
 * suite that ran before it, and must find all complete. A negative control alters one version's
 * provenance and the verifier must name it. Report: {@code
 * build/provenance-completeness-report.json}.
 */
class ProvenanceCompletenessGateTest extends IntegrationTest {

  static final Path REPORT = Path.of("build/provenance-completeness-report.json");
  private static final String VERIFIER_PASSWORD = "psc_provenance_verifier_local_only";

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  private record Run(int exit, JsonNode report, String text) {}

  private static Run verify() throws Exception {
    Class<?> main =
        Class.forName("com.psc.core.evidence.internal.provenance.ProvenanceVerifierMain");
    Method run = main.getDeclaredMethod("run", Map.class, PrintStream.class);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      int exit =
          (int)
              run.invoke(
                  null,
                  Map.of(
                      "PSC_DB_URL",
                      Containers.jdbcUrl(),
                      "PSC_DB_PROVENANCE_VERIFIER_PASSWORD",
                      VERIFIER_PASSWORD),
                  out);
      String text = bytes.toString(StandardCharsets.UTF_8).strip();
      return new Run(exit, Json.read(text), text);
    }
  }

  private static UUID versionOf(UUID evidenceId) {
    return UUID.fromString(
        Fixtures.text(
            "SELECT id::text FROM psc.evidence_version WHERE evidence_id = ?::uuid", evidenceId));
  }

  @Test
  void everyEvidenceVersionCarriesItsMandatoryProvenance() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts, "sds-1");
    String assessmentId = world.createAssessment(world.manager);
    UUID clean = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    UUID cleanEvidence = EvidenceFlow.accept(intake, world.tenant.id(), clean);
    UUID redacted = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1", "SDS-1.2");
    EvidenceFlow.toParsed(intake, redacted);
    UUID redactedEvidence =
        intake
            .accepted(
                redacted,
                EvidenceFlow.cleaned(
                    world.tenant.id(),
                    redacted,
                    DlpOutcome.REDACTED,
                    DlpRuleset.packaged().version()))
            .evidenceId();

    Run run = verify();
    Files.createDirectories(REPORT.toAbsolutePath().getParent());
    Files.writeString(REPORT, run.text());
    assertThat(run.exit()).as(run.text()).isZero();
    JsonNode report = run.report();
    assertThat(report.path("status").asString()).isEqualTo("complete");
    long checked = report.path("versionsChecked").asLong();
    assertThat(checked).isGreaterThanOrEqualTo(2);
    assertThat(report.path("versionsComplete").asLong()).isEqualTo(checked);
    assertThat(Fixtures.count("SELECT count(*) FROM psc.evidence_version"))
        .as("every version in the database was checked")
        .isEqualTo(checked);
    // The report carries identifiers and counts only, never provenance values.
    assertThat(run.text()).doesNotContain("integrityHash").doesNotContain("sourceResource");

    // Negative control: one version loses its integrity hash and its transformations.
    UUID tampered = versionOf(cleanEvidence);
    String original =
        Fixtures.text("SELECT provenance::text FROM psc.evidence_version WHERE id = ?", tampered);
    try {
      alter(
          "UPDATE psc.evidence_version SET provenance = (provenance - 'integrityHash')"
              + " || '{\"transformations\": []}' WHERE id = '"
              + tampered
              + "'");
      Run broken = verify();
      assertThat(broken.exit()).as(broken.text()).isEqualTo(1);
      assertThat(broken.report().path("status").asString()).isEqualTo("incomplete");
      JsonNode entry = null;
      for (JsonNode e : broken.report().path("failing")) {
        if (e.path("evidenceVersionId").asString().equals(tampered.toString())) {
          entry = e;
        }
      }
      assertThat(entry).as("the altered version is named").isNotNull();
      assertThat(entry.path("tenantId").asString()).isEqualTo(world.tenant.id().toString());
      assertThat(entry.path("codes").valueStream().map(JsonNode::asString))
          .contains("missing_field:integrityHash", "no_transformations");
      assertThat(broken.report().path("failuresByCode").path("no_transformations").asLong())
          .isEqualTo(1);
    } finally {
      alter(
          "UPDATE psc.evidence_version SET provenance = '"
              + original.replace("'", "''")
              + "'::jsonb WHERE id = '"
              + tampered
              + "'");
    }
    // Wrong JSON types are reported by name, and their values never reach the report (review N4).
    try {
      alter(
          "UPDATE psc.evidence_version SET provenance = jsonb_set(jsonb_set(provenance,"
              + " '{integrityHash}', '4242424242'), '{pipeline,dlp}', '\"sentinel-dlp-value\"')"
              + " WHERE id = '"
              + tampered
              + "'");
      Run typed = verify();
      assertThat(typed.exit()).as(typed.text()).isEqualTo(1);
      assertThat(typed.text()).doesNotContain("4242424242").doesNotContain("sentinel-dlp-value");
      JsonNode entry = null;
      for (JsonNode e : typed.report().path("failing")) {
        if (e.path("evidenceVersionId").asString().equals(tampered.toString())) {
          entry = e;
        }
      }
      assertThat(entry).isNotNull();
      assertThat(entry.path("codes").valueStream().map(JsonNode::asString))
          .contains("malformed:integrityHash", "malformed:pipeline.dlp");
    } finally {
      alter(
          "UPDATE psc.evidence_version SET provenance = '"
              + original.replace("'", "''")
              + "'::jsonb WHERE id = '"
              + tampered
              + "'");
    }
    assertThat(verify().exit()).isZero();
    assertThat(versionOf(redactedEvidence)).isNotNull();

    // psc_owner does not inherit the reader's policies (review N1/N3): with no tenant bound it
    // still reads none of these rows, which exist here.
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        for (String table : new String[] {"evidence_version", "evidence_mapping"}) {
          try (var rs = s.executeQuery("SELECT count(*) FROM psc." + table)) {
            rs.next();
            assertThat(rs.getLong(1)).as(table + " rows exist").isPositive();
          }
        }
        s.execute("SET LOCAL ROLE psc_owner");
        for (String table : new String[] {"evidence_version", "evidence_mapping"}) {
          try (var rs = s.executeQuery("SELECT count(*) FROM psc." + table)) {
            rs.next();
            assertThat(rs.getLong(1)).as("psc_owner reads " + table).isZero();
          }
        }
      }
      c.rollback();
    }
  }

  /** Runs an update on the append-only table with its guard trigger off for this statement. */
  private static void alter(String update) throws Exception {
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("ALTER TABLE psc.evidence_version DISABLE TRIGGER evidence_version_append_only");
        s.execute(update);
        s.execute("ALTER TABLE psc.evidence_version ENABLE TRIGGER evidence_version_append_only");
      }
      c.commit();
    }
  }

  @Test
  void onlyTheVerifierRoleRunsTheFactsDefinerAndNoRoleGainsTableAccess() throws Exception {
    String call = "SELECT count(*) FROM psc.evidence_provenance_facts(NULL, 10)";
    for (Connection c :
        new Connection[] {
          Fixtures.asApp(),
          Fixtures.asEvents(),
          DriverManager.getConnection(
              Containers.jdbcUrl(), "psc_audit_verifier", "psc_audit_verifier_local_only")
        }) {
      try (c;
          Statement s = c.createStatement()) {
        assertThatThrownBy(() -> s.executeQuery(call)).hasMessageContaining("permission denied");
      }
    }
    try (Connection verifier =
            DriverManager.getConnection(
                Containers.jdbcUrl(), "psc_provenance_verifier", VERIFIER_PASSWORD);
        Statement s = verifier.createStatement()) {
      s.executeQuery(call).close();
      // The verifier has no direct read of the evidence tables, and cannot become the reader.
      for (String table :
          new String[] {"evidence_version", "evidence_upload", "evidence_mapping"}) {
        assertThatThrownBy(() -> s.executeQuery("SELECT count(*) FROM psc." + table))
            .hasMessageContaining("permission denied");
      }
      assertThatThrownBy(() -> s.execute("SET ROLE psc_provenance_reader"))
          .hasMessageContaining("permission denied");
    }
  }
}
