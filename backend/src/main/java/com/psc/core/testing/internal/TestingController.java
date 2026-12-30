package com.psc.core.testing.internal;

import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.testing.internal.PlanContent.Limits;
import com.psc.core.testing.internal.TestJobService.JobView;
import com.psc.core.testing.internal.TestPlanService.Entered;
import com.psc.core.testing.internal.TestPlanService.PlanView;
import com.psc.core.testing.internal.TestPlanService.ProofView;
import com.psc.core.testing.internal.TestPlanService.Signature;
import com.psc.core.testing.internal.TestPlanService.TestChoice;
import com.psc.core.testing.internal.TestPlanService.TestView;
import com.psc.core.testing.internal.TestPlanService.TestsView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Security tests: what is needed, the plan, the proof, the permission and the stop. */
@RestController
@RequestMapping("/api/v1")
class TestingController {

  private static final String ID = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$";

  record NewTest(
      @NotNull @Pattern(regexp = ID) String testId,
      @NotNull @Pattern(regexp = ID) String profileId) {}

  record NewWindow(
      @NotBlank @Size(max = 64) String notBefore, @NotBlank @Size(max = 64) String notAfter) {}

  record NewLimits(
      @NotNull @Min(1) @Max(20) Integer requestsPerSecond,
      @NotNull @Min(1) @Max(20_000) Integer maxRequests,
      @NotNull @Min(1) @Max(60) Integer maxMinutes) {}

  /** Body of createTestPlan and updateTestPlan. */
  record NewPlan(
      @NotNull @Size(min = 1, max = 10) List<@NotNull @Valid NewTest> tests,
      @NotNull @Size(min = 1, max = 5) List<@NotBlank @Size(max = 255) String> targets,
      @NotNull @Valid NewWindow window,
      @NotNull @Valid NewLimits limits) {

    Entered entered() {
      return new Entered(
          tests.stream().map(t -> new TestChoice(t.testId(), t.profileId())).toList(),
          targets,
          moment(window.notBefore()),
          moment(window.notAfter()),
          new Limits(limits.requestsPerSecond(), limits.maxRequests(), limits.maxMinutes()));
    }
  }

  /** Body of setTestBlocked. */
  record Blocked(
      @NotNull Boolean blocked,
      @Pattern(regexp = "^(no_access|no_authorization|other)$") String reasonCode,
      @Size(max = 1000) String reason) {}

  /** Body of startOwnershipProof. */
  record NewProof(
      @NotBlank @Size(max = 255) String target,
      @NotNull
          @Pattern(
              regexp =
                  "^(dns_txt|http_file|aws_account_link|rdap_and_letter|third_party_authorization)$")
          String method) {}

  /** Body of signTestAuthorization. */
  record NewSignature(
      @NotNull @Pattern(regexp = "^[a-f0-9]{64}$") String planDigest,
      @NotNull UUID signedDocumentUploadId,
      @NotBlank @Size(max = 64) String validUntil) {}

  /** Body of startSecurityTest. */
  record NewJob(@NotNull @Pattern(regexp = ID) String testId) {}

  private final TestPlanService plans;
  private final TestJobService jobs;
  private final TestingSteps steps;
  private final Idempotency idempotency;
  private final Bodies bodies;

  TestingController(
      TestPlanService plans,
      TestJobService jobs,
      TestingSteps steps,
      Idempotency idempotency,
      Bodies bodies) {
    this.plans = plans;
    this.jobs = jobs;
    this.steps = steps;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  private static OffsetDateTime moment(String text) {
    try {
      return OffsetDateTime.parse(text).truncatedTo(ChronoUnit.SECONDS);
    } catch (DateTimeParseException e) {
      throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
  }

  @GetMapping("/assessments/{assessmentId}/required-tests")
  @Authz("listRequiredTests")
  @Transactional(readOnly = true)
  public TestsView listRequiredTests(@PathVariable UUID assessmentId) {
    return plans.tests(assessmentId);
  }

  @PutMapping("/assessments/{assessmentId}/required-tests/{testId}/block")
  @Authz("setTestBlocked")
  @Transactional
  public TestView setTestBlocked(
      @PathVariable UUID assessmentId, @PathVariable String testId, @RequestBody JsonNode raw) {
    Blocked body = bodies.bind(raw, Blocked.class);
    return plans.setBlocked(assessmentId, testId, body.blocked(), body.reasonCode(), body.reason());
  }

  @GetMapping("/assessments/{assessmentId}/test-plans")
  @Authz("listTestPlans")
  @Transactional(readOnly = true)
  public List<PlanView> listTestPlans(@PathVariable UUID assessmentId) {
    return plans.plans(assessmentId);
  }

  @PostMapping("/assessments/{assessmentId}/test-plans")
  @Authz("createTestPlan")
  @Transactional
  public ResponseEntity<Object> createTestPlan(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewPlan body = bodies.bind(raw, NewPlan.class);
    return idempotency.execute(
        "createTestPlan:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> plans.create(assessmentId, body.entered()));
  }

  @GetMapping("/test-plans/{testPlanId}")
  @Authz("getTestPlan")
  @Transactional(readOnly = true)
  public PlanView getTestPlan(@PathVariable UUID testPlanId) {
    return plans.plan(testPlanId);
  }

  @PutMapping("/test-plans/{testPlanId}")
  @Authz("updateTestPlan")
  @Transactional
  public PlanView updateTestPlan(
      @PathVariable UUID testPlanId,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    return plans.update(testPlanId, bodies.bind(raw, NewPlan.class).entered(), ifMatch);
  }

  @PostMapping("/test-plans/{testPlanId}/ownership-proofs")
  @Authz("startOwnershipProof")
  @Transactional
  public ResponseEntity<Object> startOwnershipProof(
      @PathVariable UUID testPlanId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewProof body = bodies.bind(raw, NewProof.class);
    return idempotency.execute(
        "startOwnershipProof:" + testPlanId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> plans.startProof(testPlanId, body.target(), body.method()));
  }

  @PostMapping("/ownership-proofs/{ownershipProofId}/verification")
  @Authz("verifyOwnershipProof")
  public ProofView verifyOwnershipProof(@PathVariable UUID ownershipProofId) {
    return steps.verifyProof(ownershipProofId);
  }

  @PostMapping("/test-plans/{testPlanId}/authorizations")
  @Authz("signTestAuthorization")
  @Transactional
  public ResponseEntity<Object> signTestAuthorization(
      @PathVariable UUID testPlanId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion,
      @RequestBody JsonNode raw) {
    NewSignature body = bodies.bind(raw, NewSignature.class);
    return idempotency.execute(
        "signTestAuthorization:" + testPlanId,
        key,
        Map.of("ifMatch", ifMatch, "request", raw),
        HttpStatus.CREATED,
        () ->
            plans.sign(
                testPlanId,
                new Signature(
                    body.planDigest(), body.signedDocumentUploadId(), moment(body.validUntil())),
                ifMatch,
                raw,
                assertion));
  }

  @GetMapping("/test-plans/{testPlanId}/jobs")
  @Authz("listTestJobs")
  @Transactional(readOnly = true)
  public List<JobView> listTestJobs(@PathVariable UUID testPlanId) {
    return jobs.list(testPlanId);
  }

  @PostMapping("/test-plans/{testPlanId}/jobs")
  @Authz("startSecurityTest")
  @Transactional
  public ResponseEntity<Object> startSecurityTest(
      @PathVariable UUID testPlanId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewJob body = bodies.bind(raw, NewJob.class);
    return idempotency.execute(
        "startSecurityTest:" + testPlanId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> jobs.start(testPlanId, body.testId()));
  }

  @PostMapping("/test-jobs/{jobId}/cancel")
  @Authz("cancelTestJob")
  public JobView cancelTestJob(@PathVariable UUID jobId) {
    return steps.cancel(jobId);
  }

  /** Stopping needs no passkey (ADR-0022). */
  @PostMapping("/test-authorizations/{authorizationId}/revocation")
  @Authz("revokeTestAuthorization")
  public TestingSteps.Stopped revokeTestAuthorization(@PathVariable UUID authorizationId) {
    return steps.revoke(authorizationId);
  }

  @PostMapping("/testing/emergency-stop")
  @Authz("emergencyStopTenantTesting")
  public TestingSteps.Stopped emergencyStopTenantTesting(
      @RequestBody(required = false) String anything) {
    return steps.stopEverything(anything); // whatever it says, it never stops the stop
  }
}
