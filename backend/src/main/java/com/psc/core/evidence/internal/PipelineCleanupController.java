package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.security.PipelineAuthz;
import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The sweeper's two operations on the pipeline listener (ADR-0010 amendment 10): which uploads'
 * originals and parser output are due for deletion, and that they are deleted. The database decides
 * what is due; the sweeper cannot name an upload it was not given.
 */
@RestController
@RequestMapping(
    path = "/internal/evidence",
    consumes = MediaType.APPLICATION_JSON_VALUE,
    produces = MediaType.APPLICATION_JSON_VALUE)
class PipelineCleanupController {

  record ClaimBody(@NotNull @Min(1) @Max(100) Integer limit) {}

  /** The quarantine key names the tenant and the upload, from which the parser output follows. */
  record DueUpload(UUID uploadId, String objectKey) {}

  record DueUploads(List<DueUpload> uploads) {

    DueUploads {
      uploads = List.copyOf(uploads);
    }
  }

  /** Nothing to report: the call itself says that the objects are deleted. */
  record CleanedBody() {}

  record CleanedResult(boolean changed) {}

  private final UploadSweep sweep;
  private final AuditLog audit;

  PipelineCleanupController(UploadSweep sweep, AuditLog audit) {
    this.sweep = sweep;
    this.audit = audit;
  }

  @PostMapping("/cleanups/claim")
  @PipelineAuthz(value = "pipelineCleanupClaim", identities = PipelineIdentity.SWEEPER)
  DueUploads claim(PipelineCaller caller, @Valid @RequestBody ClaimBody body) {
    List<DueUpload> due =
        sweep.claim(body.limit()).stream()
            .map(upload -> new DueUpload(upload.uploadId(), upload.objectKey()))
            .toList();
    if (!due.isEmpty()) {
      // The answer names uploads of several tenants, so who received it must be traceable.
      audit.recordPlatform(
          "evidenceCleanupsClaimed",
          AuditOutcome.SUCCESS,
          Map.of(
              "count", Integer.toString(due.size()),
              "identity", caller.identity().id(),
              "certificateSha256", caller.certificateSha256()));
    }
    return new DueUploads(due);
  }

  @PostMapping("/uploads/{uploadId}/cleaned")
  @PipelineAuthz(value = "pipelineCleaned", identities = PipelineIdentity.SWEEPER)
  CleanedResult cleaned(
      PipelineCaller caller, @PathVariable UUID uploadId, @Valid @RequestBody CleanedBody body) {
    String answer = sweep.complete(uploadId, caller.certificateSha256());
    return switch (answer) {
      case "cleaned" -> new CleanedResult(true);
      case "unchanged" -> new CleanedResult(false);
      default -> {
        audit.recordPlatform(
            "evidenceUploadCleaned",
            AuditOutcome.DENIED,
            Map.of(
                "uploadId", uploadId.toString(),
                "reason", answer,
                "identity", caller.identity().id(),
                "certificateSha256", caller.certificateSha256()));
        throw "UNKNOWN_UPLOAD".equals(answer)
            ? new ApiException(HttpStatus.NOT_FOUND, answer, "Unknown upload")
            : new ApiException(HttpStatus.CONFLICT, answer, "The report was refused");
      }
    };
  }
}
