package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.security.SystemContext;
import com.psc.core.shared.web.ApiException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * {@link EvidenceIntake}: binds the upload's own tenant through {@link SystemContext} (no user, no
 * roles) and applies one stage call in one transaction ({@link IntakeSteps}). Every refusal is
 * audited in its own transaction: in the upload's tenant, or as a platform event for an unknown
 * upload.
 */
@Service
class EvidenceIntakeService implements EvidenceIntake {

  private final SystemContext system;
  private final IntakeSteps steps;
  private final AuditLog audit;

  EvidenceIntakeService(SystemContext system, IntakeSteps steps, AuditLog audit) {
    this.system = system;
    this.steps = steps;
    this.audit = audit;
  }

  @Override
  public Result received(UUID uploadId, String sha256, long sizeBytes) {
    return run(uploadId, IntakeSteps.RECEIVED, () -> steps.received(uploadId, sha256, sizeBytes));
  }

  @Override
  public Result scanned(UUID uploadId, String scannerVersion, Verdict verdict, String reason) {
    return run(
        uploadId,
        IntakeSteps.SCANNED,
        () -> steps.scanned(uploadId, scannerVersion, verdict, reason));
  }

  @Override
  public Result parsed(
      UUID uploadId, String parserVersion, String intermediateSha256, String originalSha256) {
    return run(
        uploadId,
        IntakeSteps.PARSED,
        () -> steps.parsed(uploadId, parserVersion, intermediateSha256, originalSha256));
  }

  @Override
  public Result accepted(UUID uploadId, Cleaned cleaned) {
    return run(uploadId, IntakeSteps.ACCEPTED, () -> steps.accepted(uploadId, cleaned));
  }

  @Override
  public Result rejected(
      UUID uploadId, RejectionStage stage, String reason, String originalSha256) {
    return run(
        uploadId,
        IntakeSteps.REJECTED,
        () -> steps.rejected(uploadId, stage, reason, originalSha256));
  }

  @Override
  public Result failed(UUID uploadId, String reason) {
    return run(uploadId, IntakeSteps.FAILED, () -> steps.failed(uploadId, reason));
  }

  private Result run(UUID uploadId, String action, Supplier<Result> step) {
    if (uploadId == null) {
      throw refusedPlatform(action, "none", "UNKNOWN_UPLOAD");
    }
    return system
        .forUpload(
            uploadId,
            () -> {
              try {
                return step.get();
              } catch (Refused e) {
                throw refused(action, uploadId, e.code());
              } catch (ApiException e) {
                // A database guard or a transition refusal: the step rolled back.
                throw refused(action, uploadId, e.code());
              } catch (DataAccessException | IllegalStateException e) {
                // Not a refusal: audited all the same, then rethrown (review 1.5b L6). A lock wait
                // past lock_timeout is answered 409 CONCURRENT_UPDATE and audited as such (1.7 L1).
                audit(
                    action,
                    uploadId,
                    DatabaseRefusals.lockNotAvailable(e) ? "CONCURRENT_UPDATE" : "INTERNAL_ERROR");
                throw e;
              }
            })
        .orElseThrow(() -> refusedPlatform(action, uploadId.toString(), "UNKNOWN_UPLOAD"));
  }

  private Refused refused(String action, UUID uploadId, String code) {
    audit(action, uploadId, code);
    return new Refused(code);
  }

  private void audit(String action, UUID uploadId, String code) {
    Map<String, String> details = new HashMap<>(Map.of("reason", code, "source", "pipeline"));
    IntakeReporter.addTo(details);
    audit.recordIndependently(
        action, AuditOutcome.DENIED, "evidence_upload", uploadId.toString(), details);
  }

  private Refused refusedPlatform(String action, String uploadId, String code) {
    Map<String, String> details = new HashMap<>(Map.of("uploadId", uploadId, "reason", code));
    IntakeReporter.addTo(details);
    audit.recordPlatform(action, AuditOutcome.DENIED, details);
    return new Refused(code);
  }
}
