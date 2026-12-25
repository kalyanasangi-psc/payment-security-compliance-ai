package com.psc.core.evidence;

import static com.psc.core.evidence.EvidenceFlow.SIZE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.identityaccess.internal.listener.PipelineListener;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Browser;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import com.psc.core.support.TestCa;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The pipeline listener and intake over HTTP (1.5c, INTERNAL_PIPELINE_CONTRACT.md): mutual TLS with
 * a CA generated at run time, certificate-to-identity mapping, identity-to-operation enforcement,
 * one-time transitions, problem codes, audit of every refusal, and listener isolation.
 */
class PipelineIntakeTest extends IntegrationTest {

  private static final String SCANNER = "CN=psc-scanner,OU=pipeline,O=PSC Test";
  private static final String PARSER = "CN=psc-parser,OU=pipeline,O=PSC Test";
  private static final String DLP = "CN=psc-dlp,OU=pipeline,O=PSC Test";
  private static final String SWEEPER = "CN=psc-sweeper,OU=pipeline,O=PSC Test";

  private static final TestCa CA = TestCa.create("psc-test-pipeline-ca");
  private static final TestCa ROGUE = TestCa.create("psc-test-rogue-ca");
  // A scanner certificate revoked in the pipeline CA's CRL (1.7 L4).
  private static final TestCa.Issued REVOKED_SCANNER = CA.client(SCANNER);
  private static final Path STORES = stores();

  @DynamicPropertySource
  static void pipeline(DynamicPropertyRegistry registry) {
    registry.add("psc.pipeline.port", () -> "0");
    registry.add("psc.pipeline.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.pipeline.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.pipeline.key-store", () -> STORES.resolve("server.p12").toString());
    registry.add("psc.pipeline.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.pipeline.subjects.scanner", () -> SCANNER);
    registry.add("psc.pipeline.subjects.parser", () -> PARSER);
    registry.add("psc.pipeline.subjects.dlp", () -> DLP);
    registry.add("psc.pipeline.subjects.sweeper", () -> SWEEPER);
    registry.add("psc.pipeline.crl", () -> STORES.resolve("pipeline.crl").toString());
  }

  private static Path stores() {
    try {
      Path dir = Files.createTempDirectory("psc-pipeline-tls");
      CA.writeTrustStore(dir, "trust");
      CA.server().write(dir, "server");
      java.time.Instant now = java.time.Instant.now();
      CA.writeCrl(
          dir.resolve("pipeline.crl"),
          now.minusSeconds(60),
          now.plus(Duration.ofDays(1)),
          1,
          REVOKED_SCANNER.chain()[0]);
      return dir;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Value("${local.server.port}")
  private int port;

  @Autowired private PipelineListener listener;

  @Autowired private AdminListener admin;

  @TempDir Path artifacts;

  private AssessmentWorld world;
  private String assessmentId;
  private TestCa.Issued scannerCert;
  private TestCa.Issued parserCert;
  private TestCa.Issued dlpCert;
  private Caller scanner;
  private Caller parser;
  private Caller dlp;

  @BeforeEach
  void setUp() throws Exception {
    world = new AssessmentWorld(port, artifacts, "sds-1");
    assessmentId = world.createAssessment(world.manager);
    scannerCert = CA.client(SCANNER);
    parserCert = CA.client(PARSER);
    dlpCert = CA.client(DLP);
    scanner = new Caller(scannerCert);
    parser = new Caller(parserCert);
    dlp = new Caller(dlpCert);
  }

  /** An HTTPS client of the pipeline listener presenting one certificate (or none). */
  private final class Caller {
    private final HttpClient http;

    Caller(TestCa.Issued certificate) {
      this.http =
          HttpClient.newBuilder()
              .version(HttpClient.Version.HTTP_1_1)
              .sslContext(TestCa.clientContext(certificate, CA))
              .connectTimeout(Duration.ofSeconds(10))
              .build();
    }

    HttpResponse<String> post(String path, String json) throws IOException, InterruptedException {
      return http.send(
          HttpRequest.newBuilder(URI.create("https://localhost:" + listener.port() + path))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(json))
              .build(),
          HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> get(String path) throws IOException, InterruptedException {
      return http.send(
          HttpRequest.newBuilder(URI.create("https://localhost:" + listener.port() + path))
              .GET()
              .build(),
          HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> report(UUID uploadId, String stage, Map<String, Object> body)
        throws IOException, InterruptedException {
      return post(
          "/internal/evidence/uploads/" + uploadId + "/" + stage,
          Passkey.json().writeValueAsString(body));
    }
  }

  private static JsonNode status(HttpResponse<String> response, int status) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    return Json.read(response.body());
  }

  private static javax.net.ssl.TrustManager[] trustCa() throws Exception {
    java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
    store.load(null, null);
    store.setCertificateEntry("ca", CA.certificate());
    javax.net.ssl.TrustManagerFactory factory =
        javax.net.ssl.TrustManagerFactory.getInstance("PKIX");
    factory.init(store);
    return factory.getTrustManagers();
  }

  private static Map<String, Object> body(Object... pairs) {
    Map<String, Object> body = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      body.put((String) pairs[i], pairs[i + 1]);
    }
    return body;
  }

  private static String original(UUID uploadId) {
    return EvidenceFlow.sha256("synthetic-original-" + uploadId);
  }

  private static Map<String, Object> received(UUID uploadId) {
    return body("sha256", EvidenceFlow.sha256("synthetic-original-" + uploadId), "sizeBytes", SIZE);
  }

  private static Map<String, Object> accepted(UUID tenantId, UUID uploadId) {
    return body(
        "objectKey",
        tenantId + "/" + uploadId + "/cleaned.json",
        "integritySha256",
        EvidenceFlow.sha256("synthetic-cleaned-" + uploadId),
        "classification",
        "confidential",
        "dlpOutcome",
        "redacted",
        "rulesetVersion",
        DlpRuleset.packaged().version(),
        "redactionCount",
        1,
        "categories",
        List.of("pan"),
        "transformations",
        List.of(
            body(
                "step", "parse",
                "tool", "parser",
                "version", "1.0.0",
                "at", "2026-12-07T10:00:00Z")),
        "originalSha256",
        EvidenceFlow.sha256("synthetic-original-" + uploadId),
        "inputSha256",
        EvidenceFlow.intermediate(uploadId));
  }

  private static Map<String, Object> parsedBody(UUID uploadId) {
    return body(
        "parserVersion",
        "parser-1.0.0",
        "intermediateSha256",
        EvidenceFlow.intermediate(uploadId),
        "originalSha256",
        original(uploadId));
  }

  private static String fingerprint(TestCa.Issued issued) throws Exception {
    return java.util.HexFormat.of()
        .formatHex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(issued.chain()[0].getEncoded()));
  }

  private static String stage(UUID uploadId) {
    return Fixtures.text("SELECT stage FROM psc.evidence_upload WHERE id = ?", uploadId);
  }

  private static long platformDenials(String action, String reason) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.platform_audit_event WHERE action = ? AND outcome = 'denied'"
            + " AND details ->> 'reason' = ?",
        action,
        reason);
  }

  @Test
  void stagesThroughHttpAreOneTimeAndReachAcceptedEvidence() throws Exception {
    UUID tenant = world.tenant.id();
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");

    // Out of order through HTTP: 409 with the intake's code.
    assertThat(
            status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 409)
                .path("code")
                .asString())
        .isEqualTo("STAGE_ORDER");

    JsonNode first = status(scanner.report(uploadId, "received", received(uploadId)), 200);
    assertThat(first.path("stage").asString()).isEqualTo("received");
    assertThat(first.path("changed").asBoolean()).isTrue();
    // The same report again: a no-op. A conflicting one: 409.
    assertThat(
            status(scanner.report(uploadId, "received", received(uploadId)), 200)
                .path("changed")
                .asBoolean())
        .isFalse();
    assertThat(
            status(
                    scanner.report(
                        uploadId,
                        "received",
                        body("sha256", EvidenceFlow.sha256("other"), "sizeBytes", SIZE)),
                    409)
                .path("code")
                .asString())
        .isEqualTo("CONFLICTING_OUTCOME");

    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);
    JsonNode done = status(dlp.report(uploadId, "accepted", accepted(tenant, uploadId)), 200);
    assertThat(done.path("stage").asString()).isEqualTo("accepted");
    UUID evidenceId = UUID.fromString(done.path("evidenceId").asString());
    JsonNode again = status(dlp.report(uploadId, "accepted", accepted(tenant, uploadId)), 200);
    assertThat(again.path("changed").asBoolean()).isFalse();
    assertThat(again.path("evidenceId").asString()).isEqualTo(evidenceId.toString());

    // After a terminal outcome: refused.
    assertThat(
            status(dlp.report(uploadId, "failed", body("reason", "timeout")), 409)
                .path("code")
                .asString())
        .isEqualTo("UPLOAD_TERMINAL");
    assertThat(stage(uploadId)).isEqualTo("accepted");
    // Every intake audit event records the reporting identity (no certificate text).
    String byIdentity =
        "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action = ?"
            + " AND outcome = ? AND details ->> 'identity' = ?";
    String id = uploadId.toString();
    assertThat(Fixtures.count(byIdentity, id, "evidenceUploadReceived", "success", "scanner"))
        .isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, id, "evidenceUploadScanned", "success", "scanner"))
        .isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, id, "evidenceUploadParsed", "success", "parser"))
        .isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, id, "evidenceAccepted", "success", "dlp")).isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, id, "evidenceUploadParsed", "denied", "parser"))
        .isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, id, "evidenceUploadReceived", "denied", "scanner"))
        .isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, id, "evidenceUploadFailed", "denied", "dlp"))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ?"
                    + " AND action IN ('evidenceUploadReceived', 'evidenceUploadScanned',"
                    + " 'evidenceUploadParsed', 'evidenceAccepted', 'evidenceUploadRejected',"
                    + " 'evidenceUploadFailed') AND (details ->> 'identity' IS NULL"
                    + " OR details ->> 'certificateSha256' IS NULL)",
                id))
        .isZero();
    // ... and the fingerprint of the exact certificate that made the report.
    String byCertificate =
        "SELECT count(*) FROM psc.audit_event WHERE subject_id = ?"
            + " AND details ->> 'identity' = ? AND details ->> 'certificateSha256' = ?";
    assertThat(Fixtures.count(byCertificate, id, "scanner", fingerprint(scannerCert))).isEqualTo(3);
    assertThat(Fixtures.count(byCertificate, id, "parser", fingerprint(parserCert))).isEqualTo(2);
    assertThat(Fixtures.count(byCertificate, id, "dlp", fingerprint(dlpCert))).isEqualTo(2);
    // Intake refusals are audited in the upload's tenant.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'",
                uploadId.toString()))
        .isEqualTo(3);
  }

  @Test
  void acceptanceRequiresTheHashOfTheScannedOriginal() throws Exception {
    UUID tenant = world.tenant.id();
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    // Out of order with a wrong hash: the stage code wins, so no hash oracle (review L1).
    Map<String, Object> early = new LinkedHashMap<>(accepted(tenant, uploadId));
    early.put("originalSha256", EvidenceFlow.sha256("swapped-after-scan"));
    assertThat(status(dlp.report(uploadId, "accepted", early), 409).path("code").asString())
        .isEqualTo("STAGE_ORDER");
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);

    // Content swapped between scan and parse: the DLP report names another original. 409, audited.
    Map<String, Object> swapped = new LinkedHashMap<>(accepted(tenant, uploadId));
    swapped.put("originalSha256", EvidenceFlow.sha256("swapped-after-scan"));
    assertThat(status(dlp.report(uploadId, "accepted", swapped), 409).path("code").asString())
        .isEqualTo("ORIGINAL_HASH_MISMATCH");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'"
                    + " AND action = 'evidenceAccepted'"
                    + " AND details ->> 'reason' = 'ORIGINAL_HASH_MISMATCH'"
                    + " AND details ->> 'identity' = 'dlp'",
                uploadId.toString()))
        .isEqualTo(1);
    // Missing or malformed: refused before or by the intake.
    Map<String, Object> missing = new LinkedHashMap<>(accepted(tenant, uploadId));
    missing.remove("originalSha256");
    assertThat(dlp.report(uploadId, "accepted", missing).statusCode()).isEqualTo(400);
    Map<String, Object> malformed = new LinkedHashMap<>(accepted(tenant, uploadId));
    malformed.put("originalSha256", "ABC");
    assertThat(status(dlp.report(uploadId, "accepted", malformed), 409).path("code").asString())
        .isEqualTo("INVALID_INPUT");
    assertThat(stage(uploadId)).isEqualTo("parsed");

    // The hash recorded on receipt: accepted, and recorded in the version's provenance (L3).
    JsonNode done = status(dlp.report(uploadId, "accepted", accepted(tenant, uploadId)), 200);
    assertThat(done.path("stage").asString()).isEqualTo("accepted");
    assertThat(
            Fixtures.text(
                "SELECT provenance #>> '{pipeline,originalSha256}' FROM psc.evidence_version"
                    + " WHERE upload_id = ?",
                uploadId))
        .isEqualTo(original(uploadId));
    // A replay naming another original is a conflicting report, not a new acceptance.
    Map<String, Object> replay = new LinkedHashMap<>(accepted(tenant, uploadId));
    replay.put("originalSha256", EvidenceFlow.sha256("swapped-after-scan"));
    assertThat(status(dlp.report(uploadId, "accepted", replay), 409).path("code").asString())
        .isEqualTo("CONFLICTING_OUTCOME");
  }

  @Test
  void theParserMustHaveReadTheScannedOriginal() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    Map<String, Object> swapped = new LinkedHashMap<>(parsedBody(uploadId));
    swapped.put("originalSha256", EvidenceFlow.sha256("swapped-after-scan"));
    // Out of order with a wrong hash: the stage code wins, so no hash oracle.
    assertThat(status(parser.report(uploadId, "parsed", swapped), 409).path("code").asString())
        .isEqualTo("STAGE_ORDER");
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);

    // Another original than the scanned one: 409, audited, and nothing recorded.
    assertThat(status(parser.report(uploadId, "parsed", swapped), 409).path("code").asString())
        .isEqualTo("ORIGINAL_HASH_MISMATCH");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'"
                    + " AND action = 'evidenceUploadParsed'"
                    + " AND details ->> 'reason' = 'ORIGINAL_HASH_MISMATCH'"
                    + " AND details ->> 'identity' = 'parser'",
                uploadId.toString()))
        .isEqualTo(1);
    Map<String, Object> missing = new LinkedHashMap<>(parsedBody(uploadId));
    missing.remove("originalSha256");
    assertThat(parser.report(uploadId, "parsed", missing).statusCode()).isEqualTo(400);
    Map<String, Object> malformed = new LinkedHashMap<>(parsedBody(uploadId));
    malformed.put("originalSha256", "ABC");
    assertThat(status(parser.report(uploadId, "parsed", malformed), 409).path("code").asString())
        .isEqualTo("INVALID_INPUT");
    assertThat(stage(uploadId)).isEqualTo("scanned");

    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);
    // A replay is a no-op; one that names another original is a conflicting report.
    assertThat(
            status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200)
                .path("changed")
                .asBoolean())
        .isFalse();
    assertThat(status(parser.report(uploadId, "parsed", swapped), 409).path("code").asString())
        .isEqualTo("CONFLICTING_OUTCOME");
  }

  @Test
  void theDlpInputMustBeTheParsersRecordedOutput() throws Exception {
    UUID tenant = world.tenant.id();
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);

    // parsed needs the intermediate hash: missing is 400, malformed is refused by the intake.
    Map<String, Object> noHash = new LinkedHashMap<>(parsedBody(uploadId));
    noHash.remove("intermediateSha256");
    assertThat(parser.report(uploadId, "parsed", noHash).statusCode()).isEqualTo(400);
    assertThat(
            status(
                    parser.report(
                        uploadId,
                        "parsed",
                        body(
                            "parserVersion",
                            "parser-1.0.0",
                            "intermediateSha256",
                            "ABC",
                            "originalSha256",
                            original(uploadId))),
                    409)
                .path("code")
                .asString())
        .isEqualTo("INVALID_INPUT");
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);
    assertThat(
            Fixtures.text(
                "SELECT intermediate_sha256 FROM psc.evidence_upload WHERE id = ?", uploadId))
        .isEqualTo(EvidenceFlow.intermediate(uploadId));
    // A replay naming another intermediate is a conflicting report.
    assertThat(
            status(
                    parser.report(
                        uploadId,
                        "parsed",
                        body(
                            "parserVersion",
                            "parser-1.0.0",
                            "intermediateSha256",
                            EvidenceFlow.sha256("other-output"),
                            "originalSha256",
                            original(uploadId))),
                    409)
                .path("code")
                .asString())
        .isEqualTo("CONFLICTING_OUTCOME");

    // The DLP stage read something other than the parser's output: 409, audited.
    Map<String, Object> swapped = new LinkedHashMap<>(accepted(tenant, uploadId));
    swapped.put("inputSha256", EvidenceFlow.sha256("written-after-parse"));
    assertThat(status(dlp.report(uploadId, "accepted", swapped), 409).path("code").asString())
        .isEqualTo("INPUT_HASH_MISMATCH");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'"
                    + " AND action = 'evidenceAccepted'"
                    + " AND details ->> 'reason' = 'INPUT_HASH_MISMATCH'"
                    + " AND details ->> 'identity' = 'dlp'",
                uploadId.toString()))
        .isEqualTo(1);
    Map<String, Object> missing = new LinkedHashMap<>(accepted(tenant, uploadId));
    missing.remove("inputSha256");
    assertThat(dlp.report(uploadId, "accepted", missing).statusCode()).isEqualTo(400);
    assertThat(stage(uploadId)).isEqualTo("parsed");

    // The parser's output: accepted, with both hashes in the version's provenance.
    status(dlp.report(uploadId, "accepted", accepted(tenant, uploadId)), 200);
    assertThat(
            Fixtures.text(
                "SELECT provenance #>> '{pipeline,intermediateSha256}' FROM psc.evidence_version"
                    + " WHERE upload_id = ?",
                uploadId))
        .isEqualTo(EvidenceFlow.intermediate(uploadId));
    // Terminal rows never change at all (V11); V12's own write-once rule on non-terminal rows is
    // tested in EvidenceDatabaseTest.theIntermediateHashIsWrittenOnceAndBindsAcceptance.
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_upload SET intermediate_sha256 = ? WHERE id = ?",
                EvidenceFlow.sha256("rewritten"),
                uploadId))
        .hasStackTraceContaining("psc:upload_terminal");
  }

  @Test
  void theDatabaseNeedsTheIntermediateHashToParseAndOnlyThen() {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    // Not before parsing.
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_upload SET intermediate_sha256 = ? WHERE id = ?",
                EvidenceFlow.intermediate(uploadId),
                uploadId))
        .hasStackTraceContaining("psc:upload_stage_order");
    Fixtures.exec(
        "UPDATE psc.evidence_upload SET stage = 'received', received_at = now(),"
            + " received_sha256 = ?, received_size_bytes = ? WHERE id = ?",
        original(uploadId),
        EvidenceFlow.SIZE,
        uploadId);
    Fixtures.exec(
        "UPDATE psc.evidence_upload SET stage = 'scanned', scanned_at = now(),"
            + " scanner_version = 'clamav-1.4.3' WHERE id = ?",
        uploadId);
    // Parsing without it is refused.
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.evidence_upload SET stage = 'parsed', parsed_at = now(),"
                    + " parser_version = 'parser-1.0.0' WHERE id = ?",
                uploadId))
        .hasStackTraceContaining("psc:upload_stage_order");
    assertThat(stage(uploadId)).isEqualTo("scanned");
  }

  @Test
  void rejectionsRequireTheHashOfTheScannedOriginal() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);

    // The parser names another original: 409, audited with its identity; nothing recorded.
    Map<String, Object> swapped =
        body(
            "stage", "parse",
            "reason", "archive_ratio_exceeded",
            "originalSha256", EvidenceFlow.sha256("swapped-after-scan"));
    assertThat(status(parser.report(uploadId, "rejected", swapped), 409).path("code").asString())
        .isEqualTo("ORIGINAL_HASH_MISMATCH");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'"
                    + " AND action = 'evidenceUploadRejected'"
                    + " AND details ->> 'reason' = 'ORIGINAL_HASH_MISMATCH'"
                    + " AND details ->> 'identity' = 'parser'",
                uploadId.toString()))
        .isEqualTo(1);
    // Missing: 400 before the intake.
    assertThat(
            parser
                .report(uploadId, "rejected", body("stage", "parse", "reason", "archive_ratio"))
                .statusCode())
        .isEqualTo(400);
    // Malformed: refused by the intake.
    assertThat(
            status(
                    parser.report(
                        uploadId,
                        "rejected",
                        body(
                            "stage", "parse",
                            "reason", "archive_ratio_exceeded",
                            "originalSha256", "ABC")),
                    409)
                .path("code")
                .asString())
        .isEqualTo("INVALID_INPUT");
    // Out of order with a wrong hash (DLP before parsing): the stage code wins (review L1).
    assertThat(
            status(
                    dlp.report(
                        uploadId,
                        "rejected",
                        body(
                            "stage", "dlp",
                            "reason", "prohibited_track_data",
                            "originalSha256", EvidenceFlow.sha256("swapped-after-scan"))),
                    409)
                .path("code")
                .asString())
        .isEqualTo("STAGE_ORDER");
    assertThat(stage(uploadId)).isEqualTo("scanned");

    // The same check for the DLP identity.
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);
    Map<String, Object> dlpSwapped =
        body(
            "stage", "dlp",
            "reason", "prohibited_track_data",
            "originalSha256", EvidenceFlow.sha256("swapped-after-scan"));
    assertThat(status(dlp.report(uploadId, "rejected", dlpSwapped), 409).path("code").asString())
        .isEqualTo("ORIGINAL_HASH_MISMATCH");
    assertThat(stage(uploadId)).isEqualTo("parsed");

    // The hash recorded on receipt: rejected, keeping that hash.
    status(
        dlp.report(
            uploadId,
            "rejected",
            body(
                "stage", "dlp",
                "reason", "prohibited_track_data",
                "originalSha256", original(uploadId))),
        200);
    assertThat(
            Fixtures.text("SELECT original_sha256 FROM psc.evidence_upload WHERE id = ?", uploadId))
        .isEqualTo(original(uploadId));
    // A replay naming another original is a conflicting report.
    assertThat(status(dlp.report(uploadId, "rejected", dlpSwapped), 409).path("code").asString())
        .isEqualTo("CONFLICTING_OUTCOME");
  }

  /** ADR-0010 amendment 9: the stage of a failure comes from the certificate only. */
  @Test
  void aFailureCountsOnlyAtTheCallersOwnStage() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    Map<String, Object> failure = body("reason", "timeout");
    Map<String, Object> handover = body("reason", "timeout", "handover", true);
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    assertThat(code(parser.report(uploadId, "failed", handover))).isEqualTo("STAGE_ORDER");
    assertThat(code(dlp.report(uploadId, "failed", failure))).isEqualTo("STAGE_ORDER");
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    assertThat(code(scanner.report(uploadId, "failed", failure))).isEqualTo("STAGE_PASSED");
    assertThat(code(dlp.report(uploadId, "failed", handover))).isEqualTo("INVALID_INPUT");
    // A caller cannot name another stage.
    Map<String, Object> spoofed = body("reason", "timeout", "stage", "parse");
    assertThat(scanner.report(uploadId, "failed", spoofed).statusCode()).isEqualTo(400);
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);
    assertThat(code(scanner.report(uploadId, "failed", handover))).isEqualTo("STAGE_PASSED");
    assertThat(code(parser.report(uploadId, "failed", failure))).isEqualTo("STAGE_PASSED");
    assertThat(stage(uploadId)).isEqualTo("parsed");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'"
                    + " AND action = 'evidenceUploadFailed'"
                    + " AND details ->> 'reason' = 'STAGE_PASSED'"
                    + " AND details ->> 'reportedReason' = 'timeout'"
                    + " AND details ->> 'identity' = 'scanner'",
                uploadId.toString()))
        .isEqualTo(2);
    // The parser reported its result but could not hand over.
    assertThat(status(parser.report(uploadId, "failed", handover), 200).path("stage").asString())
        .isEqualTo("failed");
  }

  /** ADR-0010 amendment 10: the sweeper's two operations, and nothing else for it. */
  @Test
  void theSweeperIsGivenDueUploadsAndReportsThemCleaned() throws Exception {
    Caller sweeper = new Caller(CA.client(SWEEPER));
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String claim = "/internal/evidence/cleanups/claim";
    for (Caller stage : List.of(scanner, parser, dlp)) {
      assertThat(status(stage.post(claim, "{\"limit\": 1}"), 403).path("code").asString())
          .isEqualTo("PIPELINE_IDENTITY_NOT_PERMITTED");
      status(stage.report(uploadId, "cleaned", body()), 403);
    }
    status(sweeper.report(uploadId, "received", received(uploadId)), 403);
    status(sweeper.report(uploadId, "failed", body("reason", "timeout")), 403);
    status(sweeper.report(uploadId, "accepted", accepted(world.tenant.id(), uploadId)), 403);
    assertThat(stage(uploadId)).isEqualTo("created");
    for (String bad : List.of("{}", "{\"limit\": 0}", "{\"limit\": 101}", "{\"tenant\": 1}")) {
      status(sweeper.post(claim, bad), 400);
    }

    assertThat(code(sweeper.report(uploadId, "cleaned", body()))).isEqualTo("CLEANUP_NOT_CLAIMED");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action ="
                    + " 'evidenceUploadCleaned' AND outcome = 'denied' AND details ->> 'uploadId' = ?"
                    + " AND details ->> 'reason' = 'CLEANUP_NOT_CLAIMED'"
                    + " AND details ->> 'identity' = 'sweeper'",
                uploadId.toString()))
        .isEqualTo(1);
    status(sweeper.report(UUID.randomUUID(), "cleaned", body()), 404);
    status(sweeper.report(uploadId, "cleaned", body("tenantId", "x")), 400);

    status(scanner.report(uploadId, "failed", body("reason", "timeout")), 200);
    EvidenceFlow.dueForCleanup(uploadId);
    JsonNode due = status(sweeper.post(claim, "{\"limit\": 100}"), 200).path("uploads");
    JsonNode mine =
        due.valueStream()
            .filter(u -> u.path("uploadId").asString().equals(uploadId.toString()))
            .findFirst()
            .orElseThrow();
    assertThat(mine.path("objectKey").asString())
        .startsWith(world.tenant.id() + "/" + uploadId + "/");
    assertThat(mine.size()).isEqualTo(2);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action ="
                    + " 'evidenceCleanupsClaimed' AND details ->> 'identity' = 'sweeper'"
                    + " AND (details ->> 'count')::int = ? AND occurred_at > now() - interval '1 minute'"
                    + " AND details ->> 'certificateSha256' ~ '^[0-9a-f]{64}$'",
                due.size()))
        .isPositive();
    assertThat(status(sweeper.report(uploadId, "cleaned", body()), 200).path("changed").asBoolean())
        .isTrue();
    assertThat(status(sweeper.report(uploadId, "cleaned", body()), 200).path("changed").asBoolean())
        .isFalse();
  }

  private static String code(HttpResponse<String> response) {
    return status(response, 409).path("code").asString();
  }

  @Test
  void rejectedAndFailedReportsAndRefusalCodes() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);
    JsonNode rejected =
        status(
            dlp.report(
                uploadId,
                "rejected",
                body(
                    "stage", "dlp",
                    "reason", "prohibited_track_data",
                    "originalSha256", original(uploadId))),
            200);
    assertThat(rejected.path("stage").asString()).isEqualTo("rejected");

    UUID other = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(other, "received", received(other)), 200);
    status(
        scanner.report(
            other, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    assertThat(
            status(parser.report(other, "failed", body("reason", "parser_timeout")), 200)
                .path("stage")
                .asString())
        .isEqualTo("failed");

    // The parser rejects content at its own stage; the scanner may report a processing failure.
    UUID unparseable = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(unparseable, "received", received(unparseable)), 200);
    status(
        scanner.report(
            unparseable, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    assertThat(
            status(
                    parser.report(
                        unparseable,
                        "rejected",
                        body(
                            "stage", "parse",
                            "reason", "archive_ratio_exceeded",
                            "originalSha256", original(unparseable))),
                    200)
                .path("stage")
                .asString())
        .isEqualTo("rejected");
    UUID unscannable = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(unscannable, "received", received(unscannable)), 200);
    assertThat(
            status(scanner.report(unscannable, "failed", body("reason", "scanner_timeout")), 200)
                .path("stage")
                .asString())
        .isEqualTo("failed");

    // Successful rejections and failures record the reporting identity.
    String byIdentity =
        "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action = ?"
            + " AND outcome = 'success' AND details ->> 'identity' = ?";
    assertThat(Fixtures.count(byIdentity, uploadId.toString(), "evidenceUploadRejected", "dlp"))
        .isEqualTo(1);
    assertThat(Fixtures.count(byIdentity, other.toString(), "evidenceUploadFailed", "parser"))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(byIdentity, unparseable.toString(), "evidenceUploadRejected", "parser"))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(byIdentity, unscannable.toString(), "evidenceUploadFailed", "scanner"))
        .isEqualTo(1);

    // The identity comes only from the certificate: a query parameter cannot set it.
    UUID spoofed = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(spoofed, "received", received(spoofed)), 200);
    status(
        scanner.report(
            spoofed, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    status(parser.report(spoofed, "parsed", parsedBody(spoofed)), 200);
    JsonNode spoof =
        status(
            parser.post(
                "/internal/evidence/uploads/" + spoofed + "/rejected?identity=dlp",
                Passkey.json()
                    .writeValueAsString(
                        body("stage", "dlp", "reason", "x", "originalSha256", original(spoofed)))),
            403);
    assertThat(spoof.path("code").asString()).isEqualTo("PIPELINE_IDENTITY_NOT_PERMITTED");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'pipelineRejected'"
                    + " AND details ->> 'reason' = 'stage_not_permitted'"
                    + " AND details ->> 'identity' = 'parser' AND details ->> 'uploadId' = ?",
                spoofed.toString()))
        .isEqualTo(1);
    assertThat(stage(spoofed)).isEqualTo("parsed");

    // Unknown upload: 404 and a platform audit event.
    UUID unknown = UUID.randomUUID();
    assertThat(
            status(scanner.report(unknown, "received", received(unknown)), 404)
                .path("code")
                .asString())
        .isEqualTo("UNKNOWN_UPLOAD");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action ="
                    + " 'evidenceUploadReceived' AND details ->> 'uploadId' = ?"
                    + " AND details ->> 'reason' = 'UNKNOWN_UPLOAD'"
                    + " AND details ->> 'identity' = 'scanner'",
                unknown.toString()))
        .isEqualTo(1);
    // Structural errors: 400 before the intake.
    assertThat(
            scanner
                .post(
                    "/internal/evidence/uploads/" + other + "/received",
                    "{\"sha256\":\"x\",\"sizeBytes\":1,\"tenantId\":\"" + UUID.randomUUID() + "\"}")
                .statusCode())
        .isEqualTo(400);
    assertThat(
            scanner
                .report(
                    other, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "maybe"))
                .statusCode())
        .isEqualTo(400);
    assertThat(scanner.post("/internal/evidence/uploads/not-a-uuid/received", "{}").statusCode())
        .isEqualTo(400);
  }

  @Test
  void eachIdentityMayCallOnlyItsOwnOperationsAndRefusalsAreAudited() throws Exception {
    UUID tenant = world.tenant.id();
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    status(scanner.report(uploadId, "received", received(uploadId)), 200);
    status(
        scanner.report(
            uploadId, "scanned", body("scannerVersion", "clamav-1.4.3", "verdict", "clean")),
        200);
    status(parser.report(uploadId, "parsed", parsedBody(uploadId)), 200);

    record Attempt(
        Caller caller,
        String identity,
        String operation,
        Map<String, Object> body,
        String reason) {}

    String op = "identity_not_permitted";
    String at = "stage_not_permitted";
    Map<String, Object> scanned =
        body("scannerVersion", "clamav-1.4.3", "verdict", "rejected", "reason", "x");
    Map<String, Object> parsed = parsedBody(uploadId);
    // Every combination outside the final table (scanner: received, scanned, failed; parser:
    // parsed, rejected at parse, failed; dlp: accepted, rejected at dlp, failed).
    List<Attempt> refused =
        List.of(
            new Attempt(scanner, "scanner", "parsed", parsed, op),
            new Attempt(scanner, "scanner", "accepted", accepted(tenant, uploadId), op),
            new Attempt(
                scanner,
                "scanner",
                "rejected",
                body("stage", "scan", "reason", "x", "originalSha256", original(uploadId)),
                op),
            new Attempt(parser, "parser", "received", received(uploadId), op),
            new Attempt(parser, "parser", "scanned", scanned, op),
            new Attempt(parser, "parser", "accepted", accepted(tenant, uploadId), op),
            new Attempt(
                parser,
                "parser",
                "rejected",
                body("stage", "scan", "reason", "x", "originalSha256", original(uploadId)),
                at),
            new Attempt(
                parser,
                "parser",
                "rejected",
                body("stage", "dlp", "reason", "x", "originalSha256", original(uploadId)),
                at),
            new Attempt(dlp, "dlp", "received", received(uploadId), op),
            new Attempt(dlp, "dlp", "scanned", scanned, op),
            new Attempt(dlp, "dlp", "parsed", parsed, op),
            new Attempt(
                dlp,
                "dlp",
                "rejected",
                body("stage", "scan", "reason", "x", "originalSha256", original(uploadId)),
                at),
            new Attempt(
                dlp,
                "dlp",
                "rejected",
                body("stage", "parse", "reason", "x", "originalSha256", original(uploadId)),
                at));
    String audited =
        "SELECT count(*) FROM psc.platform_audit_event WHERE action = ? AND outcome = 'denied'"
            + " AND details ->> 'reason' = ? AND details ->> 'identity' = ?"
            + " AND details ->> 'uploadId' = ?";
    for (Attempt attempt : refused) {
      String action =
          "pipeline"
              + Character.toUpperCase(attempt.operation().charAt(0))
              + attempt.operation().substring(1);
      Object[] args = {action, attempt.reason(), attempt.identity(), uploadId.toString()};
      long before = Fixtures.count(audited, args);
      JsonNode problem =
          status(attempt.caller().report(uploadId, attempt.operation(), attempt.body()), 403);
      assertThat(problem.path("code").asString())
          .as(attempt.identity() + " -> " + attempt.operation() + " " + attempt.body())
          .isEqualTo("PIPELINE_IDENTITY_NOT_PERMITTED");
      assertThat(Fixtures.count(audited, args))
          .as(attempt.identity() + " -> " + attempt.operation() + " " + attempt.body())
          .isEqualTo(before + 1);
    }
    // Nothing reached the intake: the upload is still parsed.
    assertThat(stage(uploadId)).isEqualTo("parsed");
  }

  @Test
  void certificatesOutsideThePipelineIdentitiesAreRefusedAndAudited() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String path = "/internal/evidence/uploads/" + uploadId + "/received";
    String json = Passkey.json().writeValueAsString(received(uploadId));

    // No client certificate: 401 promptly (no renegotiation wait), audited.
    long noCert = platformDenials("pipelineAuthentication", "no_client_certificate");
    long started = System.nanoTime();
    JsonNode none = status(new Caller(null).post(path, json), 401);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
    assertThat(none.path("code").asString()).isEqualTo("PIPELINE_UNAUTHENTICATED");
    assertThat(platformDenials("pipelineAuthentication", "no_client_certificate"))
        .isEqualTo(noCert + 1);

    // The right subject from the wrong CA, presented regardless of the CAs the server advertises:
    // the handshake fails in the trust manager, audited by fingerprint only: no attacker-chosen
    // certificate text is stored (review 1.5c M2).
    long untrusted = platformDenials("pipelineAuthentication", "untrusted_client_certificate");
    TestCa.Issued rogueScanner = ROGUE.client("CN=4111111111111111,OU=pipeline,O=PSC Test");
    Caller rogue = new Caller(rogueScanner);
    assertThatThrownBy(() -> rogue.post(path, json)).isInstanceOf(IOException.class);
    assertThat(platformDenials("pipelineAuthentication", "untrusted_client_certificate"))
        .isEqualTo(untrusted + 1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action ="
                    + " 'pipelineAuthentication' AND details ->> 'certificateSha256' = ?"
                    + " AND details ->> 'issuer' = 'unrecognised'",
                fingerprint(rogueScanner)))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event"
                    + " WHERE details::text LIKE '%4111111111111111%'"
                    + " OR details::text LIKE '%psc-test-rogue-ca%'"))
        .isZero();

    // A certificate of the pipeline CA whose subject is not an identity: 403, audited.
    long unknown = platformDenials("pipelineAuthentication", "unknown_subject");
    Caller stranger = new Caller(CA.client("CN=psc-stranger,OU=pipeline,O=PSC Test"));
    assertThat(status(stranger.post(path, json), 403).path("code").asString())
        .isEqualTo("PIPELINE_FORBIDDEN");
    assertThat(platformDenials("pipelineAuthentication", "unknown_subject")).isEqualTo(unknown + 1);

    // An identity subject from a subordinate of the pipeline CA: PKIX accepts the chain, but only
    // certificates issued directly by the pipeline CA count (review 1.5c M4).
    long indirect = platformDenials("pipelineAuthentication", "issuer_not_pipeline_ca");
    Caller viaIntermediate = new Caller(CA.intermediate("psc-test-sub-ca").client(SCANNER));
    assertThat(status(viaIntermediate.post(path, json), 403).path("code").asString())
        .isEqualTo("PIPELINE_FORBIDDEN");
    assertThat(platformDenials("pipelineAuthentication", "issuer_not_pipeline_ca"))
        .isEqualTo(indirect + 1);

    // An identity subject with another extended key usage: JSSE's PKIX checks refuse it in the
    // handshake, audited like any untrusted chain (the listener also re-checks clientAuth).
    long wrongUsage = platformDenials("pipelineAuthentication", "untrusted_client_certificate");
    Caller codeSigning =
        new Caller(CA.leaf(SCANNER, org.bouncycastle.asn1.x509.KeyPurposeId.id_kp_codeSigning));
    assertThatThrownBy(() -> codeSigning.post(path, json)).isInstanceOf(IOException.class);
    assertThat(platformDenials("pipelineAuthentication", "untrusted_client_certificate"))
        .isEqualTo(wrongUsage + 1);

    // A scanner certificate of the pipeline CA that the CA's CRL revokes: the chain and subject
    // are right, but the listener refuses it on every request and audits it (1.7 L4).
    long revoked = platformDenials("pipelineAuthentication", "certificate_revoked");
    Caller revokedScanner = new Caller(REVOKED_SCANNER);
    assertThat(status(revokedScanner.post(path, json), 403).path("code").asString())
        .isEqualTo("PIPELINE_FORBIDDEN");
    assertThat(platformDenials("pipelineAuthentication", "certificate_revoked"))
        .isEqualTo(revoked + 1);

    // None of them reached the intake.
    assertThat(stage(uploadId)).isEqualTo("created");
  }

  /**
   * A failure inside the listener's own filters (here: the refusal audit cannot be written) is a
   * server error the client retries, never a 404 it would treat as final, and never a pass (review
   * 1.5c L2).
   */
  @Test
  void aFilterFailureOnThePipelineListenerIsAServerError() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String path = "/internal/evidence/uploads/" + uploadId + "/received";
    String json = Passkey.json().writeValueAsString(received(uploadId));
    Fixtures.exec("REVOKE INSERT ON psc.platform_audit_event FROM psc_app");
    try {
      HttpResponse<String> response = new Caller(null).post(path, json);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(500);
    } finally {
      Fixtures.exec("GRANT INSERT ON psc.platform_audit_event TO psc_app");
    }
    assertThat(stage(uploadId)).isEqualTo("created");
  }

  @Test
  void onlyThePipelineListenerServesInternalPathsAndItServesNothingElse() throws Exception {
    UUID uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    String json = Passkey.json().writeValueAsString(received(uploadId));
    String internal = "/internal/evidence/uploads/" + uploadId + "/received";

    // Customer listener, signed in or not, and its encoded and case variants: 404.
    for (String path :
        List.of(
            internal,
            "/%69nternal/evidence/uploads/" + uploadId + "/received",
            "/INTERNAL/evidence/uploads/" + uploadId + "/received",
            "//internal/evidence/uploads/" + uploadId + "/received",
            "/internal;x=1/evidence/uploads/" + uploadId + "/received")) {
      assertThat(world.manager.browser().post(path, json).statusCode()).as(path).isEqualTo(404);
      assertThat(new Browser(port).post(path, json).statusCode()).as(path).isEqualTo(404);
    }
    // Admin listener: 404.
    assertThat(Browser.admin(admin.port()).post(internal, json).statusCode()).isEqualTo(404);
    // TLS 1.2 and plain HTTP are refused on the pipeline listener (review 1.5c L4).
    javax.net.ssl.SSLContext tls12 = javax.net.ssl.SSLContext.getInstance("TLSv1.2");
    tls12.init(null, trustCa(), null);
    javax.net.ssl.SSLParameters only12 = new javax.net.ssl.SSLParameters();
    only12.setProtocols(new String[] {"TLSv1.2"});
    HttpClient legacy =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .sslContext(tls12)
            .sslParameters(only12)
            .build();
    assertThatThrownBy(() ->
            legacy.send(
                HttpRequest.newBuilder(
                        URI.create("https://localhost:" + listener.port() + internal))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build(),
                HttpResponse.BodyHandlers.ofString()))
        .isInstanceOf(IOException.class);
    HttpResponse<String> plain =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + listener.port() + internal))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertThat(plain.statusCode()).isEqualTo(400);
    // Pipeline listener: customer and health paths are not found.
    assertThat(scanner.get("/actuator/health").statusCode()).isEqualTo(404);
    assertThat(
            scanner
                .post("/api/v1/evidence/uploads", EvidenceFlow.body(assessmentId, List.of(), SIZE))
                .statusCode())
        .isEqualTo(404);
    assertThat(stage(uploadId)).isEqualTo("created");
  }
}
