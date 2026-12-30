package com.psc.core.testing.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.CollectedEvidence;
import com.psc.core.identityaccess.Members;
import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.testcatalogue.TestCatalogue.Tool;
import com.psc.core.testing.internal.PlanContent.PlannedTest;
import com.psc.core.testing.internal.TestNeeds.Need;
import com.psc.core.testing.internal.TestNeeds.State;
import com.psc.core.testing.internal.persistence.TestJobStore;
import com.psc.core.testing.internal.persistence.TestJobStore.Job;
import com.psc.core.testing.internal.persistence.TestJobStore.NewJob;
import com.psc.core.testing.internal.persistence.TestPlanStore;
import com.psc.core.testing.internal.persistence.TestPlanStore.Authorization;
import com.psc.core.testing.internal.persistence.TestPlanStore.Plan;
import com.psc.core.testing.internal.persistence.TestPlanStore.Proof;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.net.URI;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Runs of permitted tests (ADR-0012, ADR-0022). A person starts one; what permits it is looked at
 * again when it is handed to the testing service and when its result comes back. The service
 * reports only what happened; what the result is worth, and whose it is, is decided here and by
 * people.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TestJobService {

  static final int PER_HOUR = 20;
  private static final int LISTED = 50;

  /** Of a plan that is limited to fewer connections than requests a second. */
  private static final int CONNECTIONS = 4;

  /** For what surrounds the test itself: making its cell and handing in its result. */
  private static final int MARGIN_SECONDS = 120;

  /** The test could not be done at all; after any other reason it can be tried again as it is. */
  private static final Set<String> BLOCKED =
      Set.of(
          "isolation_failed",
          "isolation_mismatch",
          "image_missing",
          "target_unavailable",
          "job_invalid",
          "proof_missing");

  record JobView(
      UUID jobId,
      String testId,
      String target,
      String status,
      String toolVersion,
      Integer requests,
      String error,
      UUID evidenceId,
      String createdAt,
      String startedAt,
      String endedAt,
      boolean mayCancel) {}

  private final TestJobStore jobs;
  private final TestPlanStore plans;
  private final TestNeeds needs;
  private final PracticeTarget practice;
  private final VersionLookup versions;
  private final Members members;
  private final CollectedEvidence evidence;
  private final JobKeys keys;
  private final AuditLog audit;
  private final Clock clock;
  private final boolean enabled;
  private final String checkImage;

  TestJobService(
      TestJobStore jobs,
      TestPlanStore plans,
      TestNeeds needs,
      PracticeTarget practice,
      VersionLookup versions,
      Members members,
      CollectedEvidence evidence,
      JobKeys keys,
      AuditLog audit,
      Clock clock,
      @Value("${psc.testing.enabled:true}") boolean enabled,
      @Value("${psc.testing.check-image:}") String checkImage) {
    if (!checkImage.isEmpty() && !checkImage.matches("sha256:[a-f0-9]{64}")) {
      throw new IllegalStateException("psc.testing.check-image is the id of an image");
    }
    this.jobs = jobs;
    this.plans = plans;
    this.needs = needs;
    this.practice = practice;
    this.versions = versions;
    this.members = members;
    this.evidence = evidence;
    this.keys = keys;
    this.audit = audit;
    this.clock = clock;
    this.enabled = enabled;
    this.checkImage = checkImage;
  }

  // ---------- People ----------

  List<JobView> list(UUID planId) {
    Plan plan = visible(planId);
    return jobs.jobs(plan.id(), LISTED).stream().map(TestJobService::view).toList();
  }

  JobView start(UUID planId, String testId) {
    if (!enabled || !keys.ready()) {
      throw ApiException.conflict("TESTING_OFF", "Security testing is switched off");
    }
    Plan seen = visible(planId);
    if (versions.lockShared(seen.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    plans.lockPlan(planId);
    Plan plan = plans.plan(planId).orElseThrow(ApiException::notFound);
    PlannedTest test =
        needs.content(plan).tests().stream()
            .filter(t -> t.testId().equals(testId))
            .findFirst()
            .orElseThrow(
                () -> ApiException.conflict("TEST_NOT_PLANNED", "The plan has no such test"));
    Authorization permission =
        plans
            .latestAuthorization(planId)
            .filter(TestNeeds::permits)
            .orElseThrow(() ->
                ApiException.conflict("TEST_NOT_PERMITTED", "The test plan is not permitted"));
    PlanContent content = needs.content(plan);
    Need need = need(plan, test);
    String target = content.targets().getFirst();
    String obstacle =
        obstacle(plan, permission, test, need, target, OffsetDateTime.now(clock), me());
    if (obstacle != null) {
      throw ApiException.conflict(
          "TEST_" + obstacle.toUpperCase(Locale.ROOT), Obstacles.message(obstacle));
    }
    if (image(need.test().tool()) == null) {
      throw ApiException.conflict("TEST_IMAGE_MISSING", Obstacles.message("image_missing"));
    }
    if (jobs.lastHour() >= PER_HOUR) {
      throw new ApiException(
          HttpStatus.TOO_MANY_REQUESTS,
          "TOO_MANY_TESTS",
          "Too many tests were started in the last hour. Try again later");
    }
    UUID id = UUID.randomUUID();
    jobs.insert(
        new NewJob(
            id,
            planId,
            plan.versionId(),
            permission.id(),
            testId,
            need.requirementIds(),
            test.tool(),
            test.profileId(),
            target,
            me()));
    needs.refresh(plan.versionId());
    record(
        "startSecurityTest",
        id,
        Map.of(
            "testPlanId",
            planId.toString(),
            "authorizationId",
            permission.id().toString(),
            "testId",
            testId,
            "target",
            target));
    return view(jobs.job(id).orElseThrow());
  }

  /** Stopping needs neither a passkey nor a second person. */
  JobView cancel(UUID jobId) {
    Job job =
        jobs.job(jobId)
            .filter(j -> TenantContextHolder.require().canAccessProduct(j.productId()))
            .orElseThrow(ApiException::notFound);
    if (!jobs.cancel(jobId, me())) {
      throw ApiException.conflict("TEST_OVER", "The test is over already");
    }
    // Nothing else here: a state that cannot be updated must not bring the test back.
    record("cancelTestJob", jobId, Map.of("testPlanId", job.planId().toString()));
    return view(jobs.job(jobId).orElseThrow());
  }

  UUID versionOf(UUID jobId) {
    return jobs.job(jobId).orElseThrow(ApiException::notFound).versionId();
  }

  // ---------- The testing service, in the tenant of the job it holds ----------

  /** The proof to look up once more before the test, or empty after ending the job. */
  Optional<Proof> check(UUID jobId, PipelineCaller caller) {
    Job job = running(jobId);
    Plan plan = plans.plan(job.planId()).orElseThrow();
    String obstacle = obstacle(job, plan);
    if (obstacle != null) {
      end(job, obstacle, caller);
      return Optional.empty();
    }
    return proof(plan, job.target());
  }

  /** The signed job, or empty after ending it. */
  Optional<String> hand(UUID jobId, boolean proven, PipelineCaller caller) {
    Job job = running(jobId);
    Plan plan = plans.plan(job.planId()).orElseThrow();
    Authorization permission = plans.authorization(job.authorizationId()).orElseThrow();
    String obstacle = proven ? obstacle(job, plan) : "proof_missing";
    Tool tool =
        needs.content(plan).tests().stream()
            .filter(t -> t.testId().equals(job.testId()))
            .findFirst()
            .map(t -> need(plan, t))
            .map(n -> n.test().tool())
            .orElse(null);
    String image = tool == null ? null : image(tool);
    if (obstacle == null && image == null) {
      obstacle = "image_missing";
    }
    if (obstacle != null) {
      end(job, obstacle, caller);
      return Optional.empty();
    }
    String signed = keys.sign(JobKeys.JOB, claims(job, plan, permission, tool, image));
    record(
        "securityTestHanded",
        jobId,
        by(caller, Map.of("planDigest", plan.digest(), "tool", tool.toolId(), "image", image)));
    return Optional.of(signed);
  }

  private Map<String, Object> claims(
      Job job, Plan plan, Authorization permission, Tool tool, String image) {
    PlanContent content = needs.content(plan);
    long now = clock.instant().getEpochSecond();
    int seconds = content.limits().maxMinutes() * 60;
    URI target = URI.create(job.target());
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("jti", job.id().toString());
    c.put("iss", JobKeys.ISSUER);
    c.put("aud", JobKeys.AUDIENCE);
    c.put("tenant", TenantContextHolder.require().tenantId().toString());
    c.put("assessmentVersionId", plan.versionId().toString());
    c.put("planId", plan.id().toString());
    c.put("planDigest", plan.digest());
    c.put("authzRecordId", permission.id().toString());
    c.put("authzDocSha256", permission.documentSha256());
    c.put("testId", job.testId());
    c.put("toolId", tool.toolId());
    c.put("toolVersion", tool.version());
    c.put("imageDigest", image);
    c.put("profileId", job.profileId());
    c.put(
        "targets",
        List.of(
            Map.of(
                "kind", "l7_host",
                "host", target.getHost(),
                "ports", List.of(target.getPort()),
                "proofId", proof(plan, job.target()).orElseThrow().id().toString())));
    c.put("window", content.window());
    int rate = content.limits().requestsPerSecond();
    c.put("rate", Map.of("rps", rate, "concurrency", Math.min(rate, CONNECTIONS)));
    c.put("maxRuntimeSec", seconds);
    c.put("maxRequests", content.limits().maxRequests());
    c.put("intrusive", false);
    c.put(
        "approvals", List.of(permission.signedBy().toString(), permission.approvedBy().toString()));
    c.put("iat", now);
    // The permission ends the test too, also if nobody ends the permission.
    c.put("exp", Math.min(now + seconds + MARGIN_SECONDS, permission.validUntil().toEpochSecond()));
    return c;
  }

  /** Whether the test may go on. What permits it can end without anybody stopping the test. */
  boolean alive(UUID jobId, PipelineCaller caller) {
    Job job = running(jobId);
    String obstacle = obstacle(job, plans.plan(job.planId()).orElseThrow());
    if (obstacle != null) {
      end(job, obstacle, caller);
      return false;
    }
    jobs.alive(jobId);
    return true;
  }

  /** The form to post the result with, or empty after ending the job. */
  Optional<Map<String, String>> result(
      UUID jobId, String sha256, long bytes, String toolVersion, int requests, PipelineCaller by) {
    Job job = jobs.lock(jobId).orElseThrow(ApiException::notFound);
    boolean repeated = "checking".equals(job.status()) && sha256.equals(job.resultSha256());
    if (!repeated) {
      if (!"running".equals(job.status())) {
        throw over();
      }
      // The test took minutes, in which a permission, an access or the assessment may have ended.
      String obstacle = obstacle(job, plans.plan(job.planId()).orElseThrow());
      Set<String> dropped =
          obstacle == null
              ? evidence.notAssessed(job.assessmentId(), job.requirementIds())
              : Set.of();
      if (obstacle == null && dropped.containsAll(job.requirementIds())) {
        obstacle = "not_needed";
      }
      if (obstacle != null) {
        end(job, obstacle, by);
        return Optional.empty();
      }
    }
    Set<String> dropped = evidence.notAssessed(job.assessmentId(), job.requirementIds());
    Map<String, String> fields =
        evidence.announce(
            new CollectedEvidence.Result(
                jobId,
                true,
                job.assessmentId(),
                job.requirementIds().stream().filter(r -> !dropped.contains(r)).toList(),
                job.requestedBy(),
                "security-test-" + job.testId().toLowerCase(Locale.ROOT) + ".json",
                bytes,
                jobs.lastEvidence(job.versionId(), job.testId(), job.target()).orElse(null)));
    if (!repeated) {
      jobs.checking(jobId, toolVersion, requests, sha256);
      needs.refresh(job.versionId());
      record(
          "securityTestDelivered",
          jobId,
          by(by, Map.of("sha256", sha256, "requests", Integer.toString(requests))));
    }
    return Optional.of(fields);
  }

  void fail(UUID jobId, String error, PipelineCaller caller) {
    Job job = jobs.lock(jobId).orElseThrow(ApiException::notFound);
    // Once the file has arrived, its checks decide how the job ends.
    if (!"running".equals(job.status())
        && !("checking".equals(job.status()) && evidence.testAwaited(jobId))) {
      throw over();
    }
    end(job, error, caller);
  }

  @Transactional(propagation = Propagation.SUPPORTS)
  boolean enabled() {
    return enabled && keys.ready();
  }

  private void end(Job job, String error, PipelineCaller caller) {
    boolean blocked = "running".equals(job.status()) && BLOCKED.contains(error);
    jobs.end(job.id(), blocked ? "blocked" : "failed", error);
    needs.refresh(job.versionId());
    record("securityTestEnded", job.id(), by(caller, Map.of("error", error)));
  }

  // ---------- What permits a test ----------

  private String obstacle(Job job, Plan plan) {
    Authorization permission = plans.authorization(job.authorizationId()).orElseThrow();
    PlannedTest test =
        needs.content(plan).tests().stream()
            .filter(t -> t.testId().equals(job.testId()))
            .filter(t -> t.tool().equals(job.toolId()) && t.profileId().equals(job.profileId()))
            .findFirst()
            .orElse(null);
    if (test == null) {
      return "not_permitted";
    }
    return obstacle(
        plan,
        permission,
        test,
        need(plan, test),
        job.target(),
        OffsetDateTime.now(clock),
        job.requestedBy());
  }

  /** Why this test may not run now, or null. Everything is looked up; nothing is remembered. */
  private String obstacle(
      Plan plan,
      Authorization permission,
      PlannedTest test,
      Need need,
      String target,
      OffsetDateTime now,
      UUID requester) {
    PlanContent content = needs.content(plan);
    if (!enabled) {
      return "off";
    }
    if (versions.byId(plan.versionId()).filter(v -> !v.immutable()).isEmpty()) {
      return "assessment_closed";
    }
    if (!TestNeeds.permits(permission)
        || !permission.digest().equals(plan.digest())
        || !members.testingSignatory(permission.signedBy())) {
      return "not_permitted";
    }
    if (now.isBefore(OffsetDateTime.parse(content.window().notBefore()))
        || !now.isBefore(OffsetDateTime.parse(content.window().notAfter()))) {
      return "outside_window";
    }
    if (need == null || need.state() == State.NOT_NEEDED) {
      return "not_needed";
    }
    if (need.state() == State.BLOCKED || !need.test().tool().toolId().equals(test.tool())) {
      return "blocked";
    }
    if (!practice.addresses().contains(target)
        || !content.targets().contains(target)
        || proof(plan, target).isEmpty()) {
      return "proof_missing";
    }
    boolean allowed =
        members
            .activeMember(requester)
            .filter(m -> m.canAccessProduct(plan.productId()))
            .filter(m -> m.roles().stream().anyMatch(TestPlanService.PLANNERS::contains))
            .isPresent();
    return allowed ? null : "access_ended";
  }

  private Optional<Proof> proof(Plan plan, String target) {
    return plans.proofs(plan.productId(), List.of(target)).stream()
        .filter(Proof::valid)
        .findFirst();
  }

  private Need need(Plan plan, PlannedTest test) {
    VersionContext version = versions.byId(plan.versionId()).orElseThrow();
    return needs.of(version).stream()
        .filter(n -> n.test().testId().equals(test.testId()))
        .findFirst()
        .orElse(null);
  }

  private String image(Tool tool) {
    if (tool == null) {
      return null;
    }
    return tool.image() != null ? tool.image() : checkImage.isEmpty() ? null : checkImage;
  }

  // ---------- Helpers ----------

  private Plan visible(UUID planId) {
    return plans
        .plan(planId)
        .filter(p -> TenantContextHolder.require().canAccessProduct(p.productId()))
        .orElseThrow(ApiException::notFound);
  }

  private Job running(UUID jobId) {
    Job job = jobs.lock(jobId).orElseThrow(ApiException::notFound);
    if (!"running".equals(job.status())) {
      throw over();
    }
    return job;
  }

  private static ApiException over() {
    return ApiException.conflict("JOB_ENDED", "The job does not wait for this");
  }

  private static UUID me() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  private static Map<String, String> by(PipelineCaller caller, Map<String, String> more) {
    Map<String, String> details = new HashMap<>(more);
    details.put("identity", caller.identity().id());
    details.put("certificateSha256", caller.certificateSha256());
    return details;
  }

  private void record(String action, UUID jobId, Map<String, String> details) {
    audit.record(
        action, AuditOutcome.SUCCESS, "security_test_job", jobId.toString(), Map.copyOf(details));
  }

  private static JobView view(Job j) {
    boolean may =
        ("queued".equals(j.status()) || "running".equals(j.status()))
            && TenantContextHolder.require().hasAnyRole(TestPlanService.STOPPERS);
    return new JobView(
        j.id(),
        j.testId(),
        j.target(),
        j.status(),
        j.toolVersion(),
        j.requests(),
        j.error(),
        j.evidenceId(),
        text(j.createdAt()),
        text(j.startedAt()),
        text(j.testedAt() == null ? j.finishedAt() : j.testedAt()),
        may);
  }

  private static String text(OffsetDateTime at) {
    return at == null
        ? null
        : at.withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).toString();
  }
}
