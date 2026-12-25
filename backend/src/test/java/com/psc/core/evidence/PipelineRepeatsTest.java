package com.psc.core.evidence;

import static com.psc.core.evidence.EvidenceFlow.SIZE;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.evidence.EvidenceIntake.Cleaned;
import com.psc.core.evidence.EvidenceIntake.RejectionStage;
import com.psc.core.evidence.EvidenceIntake.Result;
import com.psc.core.evidence.EvidenceIntake.Transformation;
import com.psc.core.evidence.EvidenceIntake.Verdict;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.PackFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * Core's answer to every stage report at every stage of an upload (ADR-0010 amendment 9). The table
 * is shared with the pipeline tests' in-memory Core, so that the two cannot drift apart.
 */
class PipelineRepeatsTest extends IntegrationTest {

  private static final Path CASES =
      PackFixtures.REPO.resolve("evidence-collection/tests/pipeline/intake_cases.json");

  /** The reports that bring an upload to each stage. */
  private static final Map<String, List<String>> PATHS =
      Map.of(
          "created", List.of(),
          "received", List.of("received"),
          "scanned", List.of("received", "scanned_clean"),
          "parsed", List.of("received", "scanned_clean", "parsed"),
          "accepted", List.of("received", "scanned_clean", "parsed", "accepted"),
          "rejected_scan", List.of("received", "scanned_malware"),
          "rejected_parse", List.of("received", "scanned_clean", "rejected_parse"),
          "rejected_dlp", List.of("received", "scanned_clean", "parsed", "rejected_dlp"),
          "failed", List.of("failed_scan"));

  @Value("${local.server.port}")
  private int port;

  @Autowired private EvidenceIntake intake;

  @TempDir Path artifacts;

  @Test
  void everyReportAtEveryStage() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts, "sds-1");
    String assessmentId = world.createAssessment(world.manager);
    Map<String, Function<UUID, Result>> reports = reports(world.tenant.id());
    JsonNode cases = Json.read(Files.readString(CASES)).path("answers");
    assertThat(cases.propertyNames()).containsExactlyInAnyOrderElementsOf(reports.keySet());

    List<String> wrong = new ArrayList<>();
    for (String stage : PATHS.keySet()) {
      UUID uploadId = null;
      for (String report : reports.keySet()) {
        if (uploadId == null) {
          uploadId = EvidenceFlow.upload(world.manager, assessmentId, "SDS-1.1");
          for (String step : PATHS.get(stage)) {
            assertThat(reports.get(step).apply(uploadId).changed()).isTrue();
          }
        }
        String before = row(uploadId);
        long denied = denied(uploadId);
        String answer;
        try {
          Result result = reports.get(report).apply(uploadId);
          answer = result.changed() ? "changed" : "repeat";
          assertThat(denied(uploadId)).isEqualTo(denied);
          // The stages decide by this value whether to send the next message.
          assertThat(result.stage())
              .as(report + " at " + stage)
              .isEqualTo(
                  Fixtures.text("SELECT stage FROM psc.evidence_upload WHERE id = ?", uploadId));
        } catch (EvidenceIntake.Refused e) {
          answer = e.code();
          assertThat(denied(uploadId)).as("refusals are audited").isEqualTo(denied + 1);
        }
        String expected = cases.path(report).path(stage).asString();
        if (!answer.equals(expected)) {
          wrong.add(report + " at " + stage + ": " + answer + ", expected " + expected);
        }
        boolean unchanged = before.equals(row(uploadId));
        assertThat(unchanged).as(report + " at " + stage).isEqualTo(!"changed".equals(answer));
        // Anything but a change leaves the upload as it was, so the next report can use it too.
        uploadId = unchanged ? uploadId : null;
      }
    }
    assertThat(wrong).isEmpty();
  }

  private static String row(UUID uploadId) {
    return Fixtures.text(
        "SELECT to_jsonb(u)::text || (SELECT count(*) FROM psc.evidence_version v"
            + " WHERE v.upload_id = u.id) FROM psc.evidence_upload u WHERE u.id = ?",
        uploadId);
  }

  private static long denied(UUID uploadId) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.audit_event WHERE subject_id = ? AND outcome = 'denied'",
        uploadId.toString());
  }

  private Map<String, Function<UUID, Result>> reports(UUID tenant) {
    String other = EvidenceFlow.sha256("other");
    Instant later = Instant.parse("2026-12-07T11:00:00Z");
    Map<String, Function<UUID, Result>> r = new LinkedHashMap<>();
    r.put("received", u -> intake.received(u, original(u), SIZE));
    r.put("received_other_hash", u -> intake.received(u, other, SIZE));
    r.put("received_other_size", u -> intake.received(u, original(u), SIZE - 1));
    r.put("scanned_clean", u -> intake.scanned(u, "scanner-1", Verdict.CLEAN, null));
    r.put("scanned_clean_newer_scanner", u -> intake.scanned(u, "scanner-2", Verdict.CLEAN, null));
    r.put(
        "scanned_malware",
        u -> intake.scanned(u, "scanner-1", Verdict.REJECTED, "malware_detected"));
    r.put(
        "scanned_malware_newer_scanner",
        u -> intake.scanned(u, "scanner-2", Verdict.REJECTED, "malware_detected"));
    r.put("parsed", u -> intake.parsed(u, "parser-1", EvidenceFlow.intermediate(u), original(u)));
    r.put("parsed_other_output", u -> intake.parsed(u, "parser-1", other, original(u)));
    r.put(
        "parsed_other_original",
        u -> intake.parsed(u, "parser-1", EvidenceFlow.intermediate(u), other));
    r.put("rejected_parse", u -> intake.rejected(u, RejectionStage.PARSE, "too_deep", original(u)));
    r.put(
        "rejected_parse_other_original",
        u -> intake.rejected(u, RejectionStage.PARSE, "too_deep", other));
    r.put("rejected_dlp", u -> intake.rejected(u, RejectionStage.DLP, "prohibited", original(u)));
    r.put("accepted", u -> accept(tenant, u, false, null, null, null));
    r.put("accepted_other_time", u -> accept(tenant, u, false, later, null, null));
    r.put("accepted_other_key", u -> accept(tenant, u, true, null, null, null));
    r.put("accepted_other_key_and_time", u -> accept(tenant, u, true, later, null, null));
    r.put("accepted_other_key_and_content", u -> accept(tenant, u, true, null, other, null));
    r.put("accepted_other_key_and_input", u -> accept(tenant, u, true, null, null, other));
    r.put("failed_scan", u -> intake.failed(u, RejectionStage.SCAN, "timeout", false));
    r.put(
        "failed_scan_other_reason",
        u -> intake.failed(u, RejectionStage.SCAN, "internal_error", false));
    r.put("failed_scan_handover", u -> intake.failed(u, RejectionStage.SCAN, "timeout", true));
    r.put("failed_parse", u -> intake.failed(u, RejectionStage.PARSE, "timeout", false));
    r.put("failed_parse_handover", u -> intake.failed(u, RejectionStage.PARSE, "timeout", true));
    r.put("failed_dlp", u -> intake.failed(u, RejectionStage.DLP, "timeout", false));
    r.put("failed_dlp_handover", u -> intake.failed(u, RejectionStage.DLP, "timeout", true));
    return r;
  }

  private static String original(UUID uploadId) {
    return EvidenceFlow.sha256("synthetic-original-" + uploadId);
  }

  private Result accept(
      UUID tenant, UUID uploadId, boolean otherKey, Instant at, String content, String input) {
    Cleaned c = EvidenceFlow.cleaned(tenant, uploadId);
    List<Transformation> steps =
        at == null
            ? c.transformations()
            : List.of(new Transformation("parse", "parser", "1.0.0", at));
    return intake.accepted(
        uploadId,
        new Cleaned(
            otherKey ? c.objectKey() + ".again" : c.objectKey(),
            content == null ? c.integritySha256() : content,
            c.classification(),
            c.dlpOutcome(),
            c.rulesetVersion(),
            c.redactionCount(),
            c.categories(),
            steps,
            c.originalSha256(),
            input == null ? c.inputSha256() : input));
  }
}
