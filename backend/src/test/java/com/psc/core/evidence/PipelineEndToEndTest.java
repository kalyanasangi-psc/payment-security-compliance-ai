package com.psc.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.identityaccess.internal.listener.PipelineListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.core.support.TestCa;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * Cross-language end to end (1.5c plan, "End to end against Core"): uploads created through the
 * customer API, then the Python pipeline ({@code psc_evidence.pipeline.demo}) scans them with the
 * digest-pinned ClamAV from {@code compose.yaml}, parses and runs DLP, and reports every stage to
 * this Core's pipeline listener over mutual TLS with one client certificate per identity.
 *
 * <p>Needs Docker (ClamAV) and {@code uv} with the evidence-collection environment; without them
 * the test fails, it is never skipped (TEST_STRATEGY). Synthetic data only: the Python side builds
 * the samples, including the EICAR test string, at run time.
 */
class PipelineEndToEndTest extends IntegrationTest {

  private static final String SCANNER = "CN=psc-scanner,OU=pipeline,O=PSC Test";
  private static final String PARSER = "CN=psc-parser,OU=pipeline,O=PSC Test";
  private static final String DLP = "CN=psc-dlp,OU=pipeline,O=PSC Test";
  private static final String SWEEPER = "CN=psc-sweeper,OU=pipeline,O=PSC Test";

  private static final Path EVIDENCE_COLLECTION = PackFixtures.REPO.resolve("evidence-collection");
  private static final Pattern CLAMAV_IMAGE =
      Pattern.compile("(?m)^\\s*image:\\s*(\\S*clamav\\S*@sha256:[0-9a-f]{64})\\s*$");
  private static final Duration PROCESS_TIMEOUT = Duration.ofMinutes(15);

  private static final TestCa CA = TestCa.create("psc-e2e-pipeline-ca");
  private static final Path TLS = tlsDirectory();

  private static GenericContainer<?> clamav;

  @DynamicPropertySource
  static void pipeline(DynamicPropertyRegistry registry) {
    registry.add("psc.pipeline.port", () -> "0");
    registry.add("psc.pipeline.trust-store", () -> TLS.resolve("trust.p12").toString());
    registry.add("psc.pipeline.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.pipeline.key-store", () -> TLS.resolve("server.p12").toString());
    registry.add("psc.pipeline.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.pipeline.subjects.scanner", () -> SCANNER);
    registry.add("psc.pipeline.subjects.parser", () -> PARSER);
    registry.add("psc.pipeline.subjects.dlp", () -> DLP);
    registry.add("psc.pipeline.subjects.sweeper", () -> SWEEPER);
    registry.add(
        "psc.pipeline.subjects.collector", () -> "CN=psc-collector,OU=pipeline,O=PSC Test");
    registry.add("psc.pipeline.subjects.tester", () -> "CN=psc-tester,OU=pipeline,O=PSC Test");
  }

  private static Path tlsDirectory() {
    try {
      Path dir = Files.createTempDirectory("psc-e2e-tls");
      CA.writeTrustStore(dir, "trust");
      CA.server().write(dir, "server");
      return dir;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @BeforeAll
  static void startClamav() throws IOException {
    Matcher image =
        CLAMAV_IMAGE.matcher(Files.readString(PackFixtures.REPO.resolve("compose.yaml")));
    assertThat(image.find()).as("compose.yaml pins the ClamAV image by digest").isTrue();
    clamav =
        new GenericContainer<>(DockerImageName.parse(image.group(1)))
            .withExposedPorts(3310)
            // The pinned clamd configuration, read-only, and no signature updates during the test
            // (as the Python pipeline tests run it).
            .withFileSystemBind(
                PackFixtures.REPO.resolve("evidence-collection/clamav/clamd.conf").toString(),
                "/etc/clamav/clamd.conf",
                BindMode.READ_ONLY)
            .withEnv("CLAMAV_NO_FRESHCLAMD", "true")
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(10)));
    clamav.start();
  }

  @AfterAll
  static void stopClamav() {
    if (clamav != null) {
      clamav.stop();
    }
  }

  @Value("${local.server.port}")
  private int port;

  @Autowired private PipelineListener listener;

  @TempDir Path work;

  @Test
  void pythonStagesReportEachSampleToCoreOverMutualTls() throws Exception {
    AssessmentWorld world =
        new AssessmentWorld(port, Files.createDirectories(work.resolve("packs")), "sds-1");
    String assessmentId = world.createAssessment(world.manager);
    UUID tenant = world.tenant.id();

    // The Python samples (names, types, sizes) -> one upload each through the customer API.
    JsonNode samples = Json.read(demo("--samples"));
    List<Map<String, Object>> manifest = new ArrayList<>();
    Map<String, UUID> uploads = new HashMap<>();
    for (JsonNode sample : samples) {
      String name = sample.path("sample").asString();
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("assessmentId", assessmentId);
      body.put("requirementIds", List.of("SDS-1.1"));
      body.put("fileName", name + (name.endsWith("csv") ? ".csv" : ".txt"));
      body.put("contentType", sample.path("contentType").asString());
      body.put("sizeBytes", sample.path("sizeBytes").asLong());
      HttpResponse<String> created =
          world
              .manager
              .browser()
              .post("/api/v1/evidence/uploads", Passkey.json().writeValueAsString(body));
      assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
      JsonNode presigned = Json.read(created.body());
      UUID uploadId = UUID.fromString(presigned.path("uploadId").asString());
      uploads.put(name, uploadId);
      manifest.add(
          Map.of(
              "sample", name,
              "uploadId", uploadId.toString(),
              "objectKey", presigned.path("fields").path("key").asString()));
    }
    assertThat(uploads).containsOnlyKeys("clean_csv", "pan_csv", "track_data", "eicar");
    Path manifestFile =
        Files.writeString(
            work.resolve("manifest.json"), Passkey.json().writeValueAsString(manifest));

    // Certificates for the Python clients: the CA that issued Core's server certificate, and one
    // client certificate and key per stage identity.
    Path pem = Files.createDirectories(work.resolve("pem"));
    List<String> args = new ArrayList<>();
    args.add("--clamd");
    args.add(clamav.getHost() + ":" + clamav.getMappedPort(3310));
    args.add("--wait");
    args.add("600");
    args.add("--core-url");
    args.add("https://localhost:" + listener.port());
    args.add("--manifest");
    args.add(manifestFile.toString());
    args.add("--ca-file");
    args.add(CA.writeCertificatePem(pem, "ca").toString());
    for (Map.Entry<String, String> identity :
        Map.of("scanner", SCANNER, "parser", PARSER, "dlp", DLP).entrySet()) {
      TestCa.Pem files = CA.client(identity.getValue()).writePem(pem, identity.getKey());
      args.add("--" + identity.getKey() + "-cert");
      args.add(files.certificate().toString());
      args.add("--" + identity.getKey() + "-key");
      args.add(files.key().toString());
    }
    String output = demo(args.toArray(String[]::new));

    // The Python side's own view: every sample handled, nothing left in quarantine.
    Map<String, JsonNode> outcomes = new HashMap<>();
    output
        .lines()
        .filter(l -> l.startsWith("{"))
        .map(Json::read)
        .forEach(o -> outcomes.put(o.path("sample").asString(), o));
    assertThat(outcomes).as(output).containsOnlyKeys(uploads.keySet());
    outcomes
        .values()
        .forEach(o -> assertThat(o.path("leftoverQuarantine").asInt()).as(o.toString()).isZero());

    // Clean CSV: accepted with an evidence record, a version and the requirement mapping.
    UUID clean = uploads.get("clean_csv");
    assertThat(stage(clean)).isEqualTo("accepted|-");
    assertThat(dlpOutcome(clean)).isEqualTo("clean");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_record r JOIN psc.evidence_version v"
                    + " ON v.evidence_id = r.id JOIN psc.evidence_mapping m"
                    + " ON m.evidence_version_id = v.id WHERE v.upload_id = ?"
                    + " AND r.assessment_id = ?::uuid AND m.requirement_id = 'SDS-1.1'"
                    + " AND starts_with(v.object_key, ?)",
                clean,
                assessmentId,
                tenant + "/" + clean + "/"))
        .isEqualTo(1);

    // Synthetic PAN: redacted, then accepted; only the category is recorded, never the value.
    UUID pan = uploads.get("pan_csv");
    assertThat(stage(pan)).isEqualTo("accepted|-");
    assertThat(dlpOutcome(pan)).isEqualTo("redacted");
    assertThat(
            Fixtures.text(
                "SELECT provenance #>> '{pipeline,dlp,categories}' FROM psc.evidence_version"
                    + " WHERE upload_id = ?",
                pan))
        .contains("pan");

    // Track data: rejected at DLP; only the original's hash, size, type and reason are kept.
    UUID track = uploads.get("track_data");
    assertThat(stage(track)).isEqualTo("rejected|dlp");
    assertOnlyHashKept(track);

    // EICAR: rejected at the scan stage by ClamAV, never parsed.
    UUID eicar = uploads.get("eicar");
    assertThat(stage(eicar)).isEqualTo("rejected|scan");
    assertOnlyHashKept(eicar);
    assertThat(
            Fixtures.text(
                "SELECT coalesce(parser_version, '-') FROM psc.evidence_upload WHERE id = ?",
                eicar))
        .isEqualTo("-");

    // Every stage report was attributed to the identity of its certificate.
    for (UUID uploadId : uploads.values()) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action IN"
                      + " ('evidenceUploadReceived', 'evidenceUploadScanned',"
                      + " 'evidenceUploadParsed', 'evidenceAccepted', 'evidenceUploadRejected',"
                      + " 'evidenceUploadFailed') AND details ->> 'identity' IS NULL",
                  uploadId.toString()))
          .isZero();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action ="
                    + " 'evidenceUploadScanned' AND details ->> 'identity' = 'scanner'",
                eicar.toString()))
        .isEqualTo(1);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action ="
                    + " 'evidenceAccepted' AND details ->> 'identity' = 'dlp'",
                clean.toString()))
        .isEqualTo(1);
  }

  /** The real sweeper against this Core: a failed upload's files go, evidence and others stay. */
  @Test
  void thePythonSweeperDeletesWhatAStuckUploadLeft() throws Exception {
    AssessmentWorld world =
        new AssessmentWorld(port, Files.createDirectories(work.resolve("packs")), "sds-1");
    String assessmentId = world.createAssessment(world.manager);
    UUID stuck = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    UUID recent = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
    Path stores = work.resolve("stores");
    Path original = null;
    List<Path> kept = new ArrayList<>();
    for (UUID id : List.of(stuck, recent)) {
      String key = Fixtures.text("SELECT object_key FROM psc.evidence_upload WHERE id = ?", id);
      Path file = stores.resolve("quarantine").resolve(key);
      Files.createDirectories(file.getParent());
      Files.writeString(file, "synthetic original");
      Path output = stores.resolve("intermediate").resolve(key).resolveSibling("parsed-07");
      Files.createDirectories(output.getParent());
      Files.writeString(output, "synthetic parser output");
      if (id.equals(stuck)) {
        original = file;
      } else {
        kept.add(file);
        kept.add(output);
      }
    }
    Fixtures.exec(
        "UPDATE psc.evidence_upload SET stage = 'failed', failed_at = now(),"
            + " failure_reason = 'not_finished_in_time' WHERE id = ?",
        stuck);
    EvidenceFlow.dueForCleanup(stuck);

    Path pem = Files.createDirectories(work.resolve("pem"));
    TestCa.Pem files = CA.client(SWEEPER).writePem(pem, "sweeper");
    String output =
        demo(
            "--sweep",
            stores.toString(),
            "--core-url",
            "https://localhost:" + listener.port(),
            "--ca-file",
            CA.writeCertificatePem(pem, "ca").toString(),
            "--sweeper-cert",
            files.certificate().toString(),
            "--sweeper-key",
            files.key().toString());
    assertThat(Json.read(output).path("failed").asInt()).isZero();
    assertThat(Json.read(output).path("cleaned").asInt()).isGreaterThanOrEqualTo(1);
    assertThat(original).doesNotExist();
    try (var left = Files.walk(stores)) {
      assertThat(left.filter(Files::isRegularFile)).containsExactlyInAnyOrderElementsOf(kept);
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND action ="
                    + " 'evidenceUploadCleaned' AND details ->> 'identity' = 'sweeper'",
                stuck.toString()))
        .isEqualTo(1);
  }

  private static String stage(UUID uploadId) {
    return Fixtures.text(
        "SELECT stage || '|' || coalesce(rejection_stage, '-') FROM psc.evidence_upload"
            + " WHERE id = ?",
        uploadId);
  }

  private static String dlpOutcome(UUID uploadId) {
    return Fixtures.text(
        "SELECT provenance #>> '{pipeline,dlp,outcome}' FROM psc.evidence_version"
            + " WHERE upload_id = ?",
        uploadId);
  }

  private static void assertOnlyHashKept(UUID uploadId) {
    assertThat(
            Fixtures.text(
                "SELECT coalesce(file_name, '-') || '|' || (original_sha256 ~ '^[a-f0-9]{64}$')"
                    + " FROM psc.evidence_upload WHERE id = ?",
                uploadId))
        .isEqualTo("-|true");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.evidence_version WHERE upload_id = ?", uploadId))
        .isZero();
  }

  /** Runs the Python demo module with {@code uv} in the evidence-collection project; its stdout. */
  private String demo(String... args) throws IOException, InterruptedException {
    List<String> command = new ArrayList<>(List.of(uv(), "run", "python", "-I", "-m"));
    command.add("psc_evidence.pipeline.demo");
    command.addAll(List.of(args));
    Path out = Files.createTempFile(work, "demo", ".out");
    Path err = Files.createTempFile(work, "demo", ".err");
    Process process =
        new ProcessBuilder(command)
            .directory(EVIDENCE_COLLECTION.toFile())
            .redirectOutput(out.toFile())
            .redirectError(err.toFile())
            .start();
    if (!process.waitFor(PROCESS_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("pipeline demo timed out: " + Files.readString(err));
    }
    assertThat(process.exitValue())
        .as("pipeline demo failed: %s%n%s", Files.readString(out), Files.readString(err))
        .isZero();
    return Files.readString(out);
  }

  /** The {@code uv} executable: on PATH or in a usual install location; required, not skipped. */
  private static String uv() {
    List<Path> candidates = new ArrayList<>();
    for (String dir : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) {
      if (!dir.isBlank()) {
        candidates.add(Path.of(dir, "uv"));
      }
    }
    String home = System.getProperty("user.home");
    candidates.add(Path.of(home, ".local", "bin", "uv"));
    candidates.add(Path.of(home, ".cargo", "bin", "uv"));
    candidates.add(Path.of("/opt/homebrew/bin/uv"));
    candidates.add(Path.of("/usr/local/bin/uv"));
    return candidates.stream()
        .filter(Files::isExecutable)
        .findFirst()
        .map(Path::toString)
        .orElseThrow(() -> new AssertionError("uv is required for the pipeline end-to-end test"));
  }
}
