package com.psc.core.evidence.internal;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.evidence.EvidenceIntake.Cleaned;
import com.psc.core.evidence.EvidenceIntake.DlpOutcome;
import com.psc.core.evidence.EvidenceIntake.RejectionStage;
import com.psc.core.evidence.EvidenceIntake.Result;
import com.psc.core.evidence.EvidenceIntake.ScanFinding;
import com.psc.core.evidence.EvidenceIntake.ScanReport;
import com.psc.core.evidence.EvidenceIntake.Transformation;
import com.psc.core.evidence.EvidenceIntake.Verdict;
import com.psc.core.shared.security.PipelineAuthz;
import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal HTTP adapter of {@link EvidenceIntake} for the evidence pipeline (increment 1.5c,
 * INTERNAL_PIPELINE_CONTRACT.md). Served only on the pipeline listener (mutual TLS); each stage
 * identity may call only its own operations ({@link PipelineAuthz}). No body carries a tenant: the
 * intake takes it from the upload row. Structural errors are 400; intake refusals are 404 for an
 * unknown upload and 409 otherwise, each audited by the intake.
 */
@RestController
@RequestMapping(
    path = "/internal/evidence/uploads/{uploadId}",
    consumes = MediaType.APPLICATION_JSON_VALUE,
    produces = MediaType.APPLICATION_JSON_VALUE)
class PipelineIntakeController {

  /** Wire form of {@link Verdict}. */
  enum WireVerdict {
    @JsonProperty("clean")
    CLEAN,
    @JsonProperty("rejected")
    REJECTED
  }

  /**
   * Wire form of {@link RejectionStage}. Each identity may reject only at its own stage (parser:
   * {@code parse}, dlp: {@code dlp}); a scan rejection is reported through {@code scanned}. Nothing
   * may record a verdict for a stage it did not run (review 1.5c M3).
   */
  enum WireStage {
    @JsonProperty("scan")
    SCAN,
    @JsonProperty("parse")
    PARSE,
    @JsonProperty("dlp")
    DLP
  }

  /** The one stage at which each identity may report a rejection. */
  private static final Map<PipelineIdentity, WireStage> REJECTS_AT =
      Map.of(PipelineIdentity.PARSER, WireStage.PARSE, PipelineIdentity.DLP, WireStage.DLP);

  /** The stage whose failures each identity reports; never taken from the request. */
  private static final Map<PipelineIdentity, RejectionStage> FAILS_AT =
      Map.of(
          PipelineIdentity.SCANNER, RejectionStage.SCAN,
          PipelineIdentity.PARSER, RejectionStage.PARSE,
          PipelineIdentity.DLP, RejectionStage.DLP);

  /** Wire form of {@link DlpOutcome}; a rejected outcome is reported through {@code rejected}. */
  enum WireDlpOutcome {
    @JsonProperty("clean")
    CLEAN,
    @JsonProperty("redacted")
    REDACTED
  }

  record ReceivedBody(@NotNull String sha256, @NotNull Long sizeBytes) {}

  record ScannedBody(@NotNull String scannerVersion, @NotNull WireVerdict verdict, String reason) {}

  record ParsedBody(
      @NotNull String parserVersion,
      @NotNull String intermediateSha256,
      @NotNull String originalSha256) {}

  record TransformationBody(
      @NotNull String step, @NotNull String tool, @NotNull String version, @NotNull Instant at) {}

  record AcceptedBody(
      @NotNull String objectKey,
      @NotNull String integritySha256,
      @NotNull String classification,
      @NotNull WireDlpOutcome dlpOutcome,
      @NotNull String rulesetVersion,
      @NotNull Integer redactionCount,
      @NotNull @Size(max = 64) List<@NotNull String> categories,
      @NotNull @Size(max = 32) List<@NotNull @Valid TransformationBody> transformations,
      @NotNull String originalSha256,
      @NotNull String inputSha256,
      @Size(max = 20) List<@NotNull @Valid ScanBody> scanReports) {}

  record ScanBody(
      @NotNull @Pattern(regexp = "sarif|trivy|cyclonedx|security_test") String format,
      @Size(max = 200) String tool,
      @Size(max = 200) String toolVersion,
      @Size(max = 500) String target,
      Instant scannedAt,
      Boolean completed,
      @Min(0) Integer components,
      @NotNull @Min(0) Integer findings,
      @NotNull @Min(0) Integer notUnderstood,
      @NotNull @Size(max = 500) List<@NotNull @Valid FindingBody> items) {}

  record FindingBody(
      @NotNull @Size(min = 1, max = 200) String rule,
      @Size(max = 300) String title,
      @NotNull @Pattern(regexp = "critical|high|medium|low|info|unknown") String severity,
      @Size(max = 300) String component,
      @Size(max = 100) String componentVersion,
      @Size(max = 200) String fixedVersion,
      @Size(max = 500) String place,
      @Min(1) Integer line) {}

  record RejectedBody(
      @NotNull WireStage stage, @NotNull String reason, @NotNull String originalSha256) {}

  /** {@code handover}: the next stage's message could not be sent; absent means false. */
  record FailedBody(@NotNull String reason, Boolean handover) {}

  /** Response of every operation; {@code evidenceId} only once accepted. */
  record StageResult(String stage, boolean changed, UUID evidenceId) {}

  private final EvidenceIntake intake;
  private final AuditLog audit;

  PipelineIntakeController(EvidenceIntake intake, AuditLog audit) {
    this.intake = intake;
    this.audit = audit;
  }

  @PostMapping("/received")
  @PipelineAuthz(value = "pipelineReceived", identities = PipelineIdentity.SCANNER)
  StageResult received(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody ReceivedBody body) {
    return call(caller, () -> intake.received(uploadId, body.sha256(), body.sizeBytes()));
  }

  @PostMapping("/scanned")
  @PipelineAuthz(value = "pipelineScanned", identities = PipelineIdentity.SCANNER)
  StageResult scanned(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody ScannedBody body) {
    Verdict verdict = Verdict.valueOf(body.verdict().name());
    return call(
        caller, () -> intake.scanned(uploadId, body.scannerVersion(), verdict, body.reason()));
  }

  @PostMapping("/parsed")
  @PipelineAuthz(value = "pipelineParsed", identities = PipelineIdentity.PARSER)
  StageResult parsed(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody ParsedBody body) {
    return call(
        caller,
        () ->
            intake.parsed(
                uploadId, body.parserVersion(), body.intermediateSha256(), body.originalSha256()));
  }

  @PostMapping("/accepted")
  @PipelineAuthz(value = "pipelineAccepted", identities = PipelineIdentity.DLP)
  StageResult accepted(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody AcceptedBody body) {
    Cleaned cleaned =
        new Cleaned(
            body.objectKey(),
            body.integritySha256(),
            body.classification(),
            DlpOutcome.valueOf(body.dlpOutcome().name()),
            body.rulesetVersion(),
            body.redactionCount(),
            body.categories(),
            body.transformations().stream()
                .map(t -> new Transformation(t.step(), t.tool(), t.version(), t.at()))
                .toList(),
            body.originalSha256(),
            body.inputSha256(),
            body.scanReports() == null
                ? List.of()
                : body.scanReports().stream().map(PipelineIntakeController::scan).toList());
    return call(caller, () -> intake.accepted(uploadId, cleaned));
  }

  private static ScanReport scan(ScanBody s) {
    return new ScanReport(
        s.format(),
        s.tool(),
        s.toolVersion(),
        s.target(),
        s.scannedAt(),
        s.completed(),
        s.components(),
        s.findings(),
        s.notUnderstood(),
        s.items().stream()
            .map(f ->
                new ScanFinding(
                    f.rule(),
                    f.title(),
                    f.severity(),
                    f.component(),
                    f.componentVersion(),
                    f.fixedVersion(),
                    f.place(),
                    f.line()))
            .toList());
  }

  @PostMapping("/rejected")
  @PipelineAuthz(
      value = "pipelineRejected",
      identities = {PipelineIdentity.PARSER, PipelineIdentity.DLP})
  StageResult rejected(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody RejectedBody body) {
    if (REJECTS_AT.get(caller.identity()) != body.stage()) {
      Map<String, String> details = new HashMap<>();
      details.put("identity", caller.identity().id());
      details.put("certificateSha256", caller.certificateSha256());
      details.put("reason", "stage_not_permitted");
      details.put("stage", body.stage().name().toLowerCase(Locale.ROOT));
      details.put("uploadId", uploadId.toString());
      audit.recordPlatform("pipelineRejected", AuditOutcome.DENIED, details);
      throw ApiException.forbidden(
          "PIPELINE_IDENTITY_NOT_PERMITTED", "This identity may not reject at this stage");
    }
    RejectionStage stage = RejectionStage.valueOf(body.stage().name());
    return call(
        caller, () -> intake.rejected(uploadId, stage, body.reason(), body.originalSha256()));
  }

  @PostMapping("/failed")
  @PipelineAuthz(
      value = "pipelineFailed",
      identities = {PipelineIdentity.SCANNER, PipelineIdentity.PARSER, PipelineIdentity.DLP})
  StageResult failed(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody FailedBody body) {
    RejectionStage stage = FAILS_AT.get(caller.identity());
    boolean handover = Boolean.TRUE.equals(body.handover());
    return call(caller, () -> intake.failed(uploadId, stage, body.reason(), handover));
  }

  /**
   * Runs one intake call as {@code caller} (recorded in the intake's audit events); refusals,
   * already audited by the intake, become problem responses.
   */
  private static StageResult call(PipelineCaller caller, Supplier<Result> step) {
    try {
      Result result = IntakeReporter.as(caller, step);
      return new StageResult(result.stage(), result.changed(), result.evidenceId());
    } catch (EvidenceIntake.Refused e) {
      throw "UNKNOWN_UPLOAD".equals(e.code())
          ? new ApiException(HttpStatus.NOT_FOUND, e.code(), "Unknown upload")
          : new ApiException(HttpStatus.CONFLICT, e.code(), "The stage report was refused");
    }
  }
}
