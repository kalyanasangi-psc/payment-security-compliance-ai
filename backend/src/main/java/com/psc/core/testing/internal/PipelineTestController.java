package com.psc.core.testing.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.security.PipelineAuthz;
import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.security.SystemContext;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testing.internal.persistence.TestJobStore;
import com.psc.core.testing.internal.persistence.TestJobStore.Claim;
import com.psc.core.testing.internal.persistence.TestPlanStore.Proof;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The testing service's operations on the pipeline listener (ADR-0012 amendment 1). It gets one
 * signed job at a time and can name only the job whose lease it holds; it reads nothing else.
 */
@RestController
@RequestMapping(
    path = "/internal/test-jobs",
    consumes = MediaType.APPLICATION_JSON_VALUE,
    produces = MediaType.APPLICATION_JSON_VALUE)
class PipelineTestController {

  /** The largest result; it lists at most 500 findings. */
  static final long MAX_BYTES = 1_048_576L;

  /** Jobs that may not run any more are ended on the way to the next one. */
  private static final int TRIES = 10;

  private static final String TOOL_VERSION = "^[A-Za-z0-9][A-Za-z0-9._+:-]{0,63}$";

  record Nothing() {}

  record JobAnswer(UUID jobId, UUID lease, String job) {}

  record ListAnswer(String list) {}

  record HeldBody(@NotNull UUID lease) {}

  record ResultBody(
      @NotNull UUID lease,
      @NotNull @Pattern(regexp = "^[a-f0-9]{64}$") String sha256,
      @NotNull @Min(1) @Max(MAX_BYTES) Long sizeBytes,
      @NotNull @Min(0) @Max(1_000_000) Integer requests,
      @NotNull @Pattern(regexp = TOOL_VERSION) String toolVersion) {}

  record FormAnswer(Map<String, String> fields) {}

  record FailedBody(
      @NotNull UUID lease,
      @NotNull
          @Pattern(
              regexp =
                  "^(isolation_failed|isolation_mismatch|image_missing|target_unavailable"
                      + "|job_invalid|tool_failed|time_over|limit_reached|not_complete|stopped"
                      + "|upload_failed|internal_error)$")
          String reason) {}

  record Done(boolean ended) {}

  private final TestJobStore store;
  private final TestJobService jobs;
  private final PracticeTarget practice;
  private final JobKeys keys;
  private final SystemContext system;
  private final AuditLog audit;
  private final Clock clock;
  private final TransactionTemplate transaction;

  PipelineTestController(
      TestJobStore store,
      TestJobService jobs,
      PracticeTarget practice,
      JobKeys keys,
      SystemContext system,
      AuditLog audit,
      Clock clock,
      PlatformTransactionManager transactionManager) {
    this.store = store;
    this.jobs = jobs;
    this.practice = practice;
    this.keys = keys;
    this.system = system;
    this.audit = audit;
    this.clock = clock;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /** The next job, or one with null fields when there is none. */
  @PostMapping("/claim")
  @PipelineAuthz(value = "testJobClaim", identities = PipelineIdentity.TESTER)
  JobAnswer claim(PipelineCaller caller, @Valid @RequestBody Nothing body) {
    for (int i = 0; jobs.enabled() && i < TRIES; i++) {
      Optional<Claim> claim = store.claim();
      if (claim.isEmpty()) {
        break;
      }
      UUID job = claim.get().jobId();
      UUID lease = claim.get().lease();
      Optional<String> signed =
          system.forTestJob(job, lease, () -> prepare(job, caller)).flatMap(found -> found);
      if (signed.isPresent()) {
        return new JobAnswer(job, lease, signed.get());
      }
    }
    return new JobAnswer(null, null, null);
  }

  /**
   * Control over the target is looked up once more right before the test, without a transaction.
   */
  private Optional<String> prepare(UUID job, PipelineCaller caller) {
    Optional<Proof> proof = transaction.execute(tx -> jobs.check(job, caller));
    if (proof.isEmpty()) {
      return Optional.empty();
    }
    Proof p = proof.get();
    boolean holds = practice.stillHolds(p.target(), p.id(), p.challenge());
    return transaction.execute(tx -> jobs.hand(job, holds, caller));
  }

  /** What was stopped since it was handed out. Without a young one the service runs nothing. */
  @PostMapping("/withdrawn")
  @PipelineAuthz(value = "testJobsWithdrawn", identities = PipelineIdentity.TESTER)
  ListAnswer withdrawn(PipelineCaller caller, @Valid @RequestBody Nothing body) {
    if (!keys.ready()) {
      throw ApiException.notFound();
    }
    // The moment first: a list never claims to know what happened while it was written.
    long now = clock.instant().getEpochSecond();
    List<String> ended = store.withdrawn().stream().map(UUID::toString).toList();
    return new ListAnswer(
        keys.sign(
            JobKeys.WITHDRAWALS,
            Map.of(
                "iss",
                JobKeys.ISSUER,
                "aud",
                JobKeys.AUDIENCE,
                "iat",
                now,
                "jobs",
                ended,
                "everything",
                !jobs.enabled())));
  }

  @PostMapping("/{jobId}/alive")
  @PipelineAuthz(value = "testJobAlive", identities = PipelineIdentity.TESTER)
  Done alive(PipelineCaller caller, @PathVariable UUID jobId, @Valid @RequestBody HeldBody body) {
    return held(
        "testJobAlive", caller, jobId, body.lease(), () -> new Done(!jobs.alive(jobId, caller)));
  }

  @PostMapping("/{jobId}/result")
  @PipelineAuthz(value = "testJobResult", identities = PipelineIdentity.TESTER)
  FormAnswer result(
      PipelineCaller caller, @PathVariable UUID jobId, @Valid @RequestBody ResultBody body) {
    Optional<Map<String, String>> fields;
    try {
      fields =
          held(
              "testJobResult",
              caller,
              jobId,
              body.lease(),
              () ->
                  jobs.result(
                      jobId,
                      body.sha256(),
                      body.sizeBytes(),
                      body.toolVersion(),
                      body.requests(),
                      caller));
    } catch (ApiException e) {
      String error = ends(e.code());
      if (error == null) {
        throw e;
      }
      held(
          "testJobResult",
          caller,
          jobId,
          body.lease(),
          () -> {
            jobs.fail(jobId, error, caller);
            return new Done(true);
          });
      fields = Optional.empty();
    }
    return new FormAnswer(
        fields.orElseThrow(() -> ApiException.conflict("JOB_ENDED", "The job has ended")));
  }

  @PostMapping("/{jobId}/failed")
  @PipelineAuthz(value = "testJobFailed", identities = PipelineIdentity.TESTER)
  Done failed(
      PipelineCaller caller, @PathVariable UUID jobId, @Valid @RequestBody FailedBody body) {
    return held(
        "testJobFailed",
        caller,
        jobId,
        body.lease(),
        () -> {
          jobs.fail(jobId, body.reason(), caller);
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
        .forTestJob(jobId, lease, () -> transaction.execute(tx -> work.get()))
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
