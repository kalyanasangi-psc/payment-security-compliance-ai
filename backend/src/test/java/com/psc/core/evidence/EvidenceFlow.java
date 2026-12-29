package com.psc.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.EvidenceIntake.Cleaned;
import com.psc.core.evidence.EvidenceIntake.DlpOutcome;
import com.psc.core.evidence.EvidenceIntake.Transformation;
import com.psc.core.evidence.EvidenceIntake.Verdict;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Synthetic upload and pipeline steps for evidence tests (no real content anywhere). */
final class EvidenceFlow {

  static final long SIZE = 2048;

  private EvidenceFlow() {}

  /** SHA-256 of a synthetic label, computed at run time. */
  static String sha256(String label) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(label.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The synthetic hash a parser reports for an upload's intermediate output. */
  static String intermediate(UUID uploadId) {
    return sha256("synthetic-intermediate-" + uploadId);
  }

  static String body(String assessmentId, List<String> requirementIds, long sizeBytes) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("assessmentId", assessmentId);
    body.put("requirementIds", requirementIds);
    body.put("fileName", "firewall-review.pdf");
    body.put("contentType", "application/pdf");
    body.put("sizeBytes", sizeBytes);
    return Passkey.json().writeValueAsString(body);
  }

  static HttpResponse<String> create(Actor by, String assessmentId, String... requirementIds) {
    return by.browser()
        .post("/api/v1/evidence/uploads", body(assessmentId, List.of(requirementIds), SIZE));
  }

  /** Creates an upload (201) and returns its id. */
  static UUID upload(Actor by, String assessmentId, String... requirementIds) {
    HttpResponse<String> response = create(by, assessmentId, requirementIds);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return UUID.fromString(Json.read(response.body()).path("uploadId").asString());
  }

  /** Announces a file that replaces the evidence. */
  static HttpResponse<String> replace(
      Actor by, String assessmentId, UUID evidence, String... requirementIds) {
    ObjectNode body =
        (ObjectNode) Passkey.json().readTree(body(assessmentId, List.of(requirementIds), SIZE));
    body.put("replacesEvidenceId", evidence.toString());
    return by.browser().post("/api/v1/evidence/uploads", body.toString());
  }

  /** Receives, scans clean and parses the upload. */
  static String toParsed(EvidenceIntake intake, UUID uploadId) {
    String hash = sha256("synthetic-original-" + uploadId);
    intake.received(uploadId, hash, SIZE);
    intake.scanned(uploadId, "scanner-1.0.0", Verdict.CLEAN, null);
    intake.parsed(uploadId, "parser-1.0.0", intermediate(uploadId), hash);
    return hash;
  }

  static Cleaned cleaned(UUID tenantId, UUID uploadId) {
    return cleaned(tenantId, uploadId, DlpOutcome.CLEAN, DlpRuleset.packaged().version());
  }

  static Cleaned cleaned(UUID tenantId, UUID uploadId, DlpOutcome outcome, String version) {
    boolean redacted = outcome != DlpOutcome.CLEAN;
    return new Cleaned(
        tenantId + "/" + uploadId + "/cleaned.json",
        sha256("synthetic-cleaned-" + uploadId),
        "confidential",
        outcome,
        version,
        redacted ? 1 : 0,
        redacted ? List.of("pan") : List.of(),
        List.of(
            new Transformation("parse", "parser", "1.0.0", Instant.parse("2026-12-07T10:00:00Z"))),
        sha256("synthetic-original-" + uploadId),
        intermediate(uploadId));
  }

  /** Runs the whole pipeline to accepted and returns the evidence id. */
  static UUID accept(EvidenceIntake intake, UUID tenantId, UUID uploadId) {
    toParsed(intake, uploadId);
    EvidenceIntake.Result result = intake.accepted(uploadId, cleaned(tenantId, uploadId));
    assertThat(result.stage()).isEqualTo("accepted");
    return result.evidenceId();
  }

  /** Makes a finished upload due for the sweeper (V25), without waiting 13 hours. */
  static void dueForCleanup(UUID uploadId) {
    Fixtures.exec(
        "UPDATE psc.evidence_upload_cleanup SET uploaded_at = now() - interval '13 hours'"
            + " WHERE upload_id = ?",
        uploadId);
  }

  static JsonNode status(Actor by, UUID uploadId) {
    HttpResponse<String> response = by.browser().get("/api/v1/evidence/uploads/" + uploadId);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return Json.read(response.body());
  }

  /** Accepted evidence whose cleaned text can be opened, as reading it needs. */
  static UUID readable(
      EvidenceIntake intake,
      Actor by,
      UUID tenantId,
      String assessmentId,
      String text,
      String... requirementIds) {
    return readable(intake, tenantId, upload(by, assessmentId, requirementIds), text);
  }

  static UUID readable(EvidenceIntake intake, UUID tenantId, UUID upload, String text) {
    toParsed(intake, upload);
    Cleaned c = cleaned(tenantId, upload);
    try {
      Path file = IntegrationTest.CLEANED_FILES.resolve(c.objectKey());
      Files.createDirectories(file.getParent());
      Files.writeString(file, text);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    return intake
        .accepted(
            upload,
            new Cleaned(
                c.objectKey(),
                sha256(text),
                c.classification(),
                c.dlpOutcome(),
                c.rulesetVersion(),
                c.redactionCount(),
                c.categories(),
                c.transformations(),
                c.originalSha256(),
                c.inputSha256()))
        .evidenceId();
  }
}
