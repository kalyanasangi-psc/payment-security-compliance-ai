package com.psc.core.connections.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.connections.internal.CollectionSteps.Assignment;
import com.psc.core.connections.internal.CollectionSteps.Delivery;
import com.psc.core.connections.internal.persistence.ConnectionStore;
import com.psc.core.shared.security.PipelineAuthz;
import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.security.SystemContext;
import com.psc.core.shared.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The collector's operations on the pipeline listener (ADR-0023 amendment 2). It gets one job at a
 * time with the credential for it, and can name only a job whose lease it holds. What the evidence
 * is worth, whose it is and what it belongs to are decided here, never by the collector.
 */
@RestController
@RequestMapping(
    path = "/internal/collections",
    consumes = MediaType.APPLICATION_JSON_VALUE,
    produces = MediaType.APPLICATION_JSON_VALUE)
class PipelineCollectionController {

  /** The largest file a collection may make; evidence of this kind is small. */
  static final long MAX_BYTES = 2_097_152L;

  /** Jobs that may not run any more are ended on the way to the next one. */
  private static final int TRIES = 10;

  private static final String TOOL_VERSION = "^[A-Za-z0-9][A-Za-z0-9._+:-]{0,63}$";

  record ClaimBody() {}

  record JobAnswer(UUID jobId, UUID lease, Assignment assignment) {}

  record ResultBody(
      @NotNull UUID lease,
      @NotNull @Pattern(regexp = "^[a-f0-9]{64}$") String sha256,
      @NotNull @Min(1) @Max(MAX_BYTES) Long sizeBytes,
      @NotNull @Min(0) @Max(10_000) Integer notRead,
      @NotNull @Pattern(regexp = TOOL_VERSION) String collectorVersion) {}

  record CheckedBody(
      @NotNull UUID lease, @NotNull @Pattern(regexp = TOOL_VERSION) String collectorVersion) {}

  record FailedBody(
      @NotNull UUID lease,
      @NotNull
          @Pattern(
              regexp =
                  "^(access_refused|not_found|rate_limited|source_unavailable|address_forbidden"
                      + "|unexpected_answer|too_large|upload_failed|internal_error)$")
          String reason) {}

  record Done(boolean ended) {}

  private final ConnectionStore store;
  private final CollectionSteps steps;
  private final SystemContext system;
  private final AuditLog audit;
  private final boolean enabled;

  PipelineCollectionController(
      ConnectionStore store,
      CollectionSteps steps,
      SystemContext system,
      AuditLog audit,
      @Value("${psc.collection.enabled:true}") boolean enabled) {
    this.store = store;
    this.steps = steps;
    this.system = system;
    this.audit = audit;
    this.enabled = enabled;
  }

  /** The next job, or one with null fields when there is none. */
  @PostMapping("/claim")
  @PipelineAuthz(value = "collectionClaim", identities = PipelineIdentity.COLLECTOR)
  JobAnswer claim(PipelineCaller caller, @Valid @RequestBody ClaimBody body) {
    for (int i = 0; enabled && i < TRIES; i++) {
      Optional<ConnectionStore.Claim> claim = store.claim();
      if (claim.isEmpty()) {
        break;
      }
      UUID job = claim.get().jobId();
      UUID lease = claim.get().lease();
      Optional<Assignment> assignment =
          system
              .forCollectionJob(job, lease, () -> steps.prepare(job, caller))
              .flatMap(found -> found);
      if (assignment.isPresent()) {
        return new JobAnswer(job, lease, assignment.get());
      }
    }
    return new JobAnswer(null, null, null);
  }

  @PostMapping("/{jobId}/result")
  @PipelineAuthz(value = "collectionResult", identities = PipelineIdentity.COLLECTOR)
  Delivery result(
      PipelineCaller caller, @PathVariable UUID jobId, @Valid @RequestBody ResultBody body) {
    return held(
        "collectionResult",
        caller,
        jobId,
        body.lease(),
        () -> {
          try {
            return steps.deliver(
                jobId,
                body.sha256(),
                body.sizeBytes(),
                body.notRead(),
                body.collectorVersion(),
                caller);
          } catch (ApiException e) {
            String error = ends(e.code());
            if (error == null) {
              throw e;
            }
            steps.fail(jobId, error, caller);
            return new Delivery(null);
          }
        });
  }

  @PostMapping("/{jobId}/checked")
  @PipelineAuthz(value = "collectionChecked", identities = PipelineIdentity.COLLECTOR)
  Done checked(
      PipelineCaller caller, @PathVariable UUID jobId, @Valid @RequestBody CheckedBody body) {
    return held(
        "collectionChecked",
        caller,
        jobId,
        body.lease(),
        () -> {
          steps.checked(jobId, body.collectorVersion(), caller);
          return new Done(true);
        });
  }

  @PostMapping("/{jobId}/failed")
  @PipelineAuthz(value = "collectionFailed", identities = PipelineIdentity.COLLECTOR)
  Done failed(
      PipelineCaller caller, @PathVariable UUID jobId, @Valid @RequestBody FailedBody body) {
    return held(
        "collectionFailed",
        caller,
        jobId,
        body.lease(),
        () -> {
          steps.fail(jobId, body.reason(), caller);
          return new Done(true);
        });
  }

  /** Refusals that end the job; it would only be refused again. */
  private static String ends(String code) {
    return switch (code) {
      case "QUOTA_EXCEEDED" -> "quota_reached";
      case "VERSION_IMMUTABLE" -> "assessment_closed";
      default -> null;
    };
  }

  private <T> T held(
      String action, PipelineCaller caller, UUID jobId, UUID lease, Supplier<T> work) {
    return system
        .forCollectionJob(jobId, lease, work)
        .orElseThrow(() -> {
          audit.recordPlatform(
              action,
              AuditOutcome.DENIED,
              Map.of(
                  "jobId", jobId.toString(),
                  "reason", "UNKNOWN_JOB",
                  "identity", caller.identity().id(),
                  "certificateSha256", caller.certificateSha256()));
          return new ApiException(HttpStatus.NOT_FOUND, "UNKNOWN_JOB", "Unknown job");
        });
  }
}
