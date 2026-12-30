package com.psc.core.connections.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.connections.internal.persistence.ConnectionStore;
import com.psc.core.connections.internal.persistence.ConnectionStore.Connection;
import com.psc.core.connections.internal.persistence.ConnectionStore.Job;
import com.psc.core.connections.internal.persistence.ConnectionStore.Plan;
import com.psc.core.evidence.CollectedEvidence;
import com.psc.core.identityaccess.Members;
import com.psc.core.shared.security.EnvelopeEncryptor;
import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** One transaction per call of the collector, in the job's tenant (bound by the caller). */
@Component
class CollectionSteps {

  static final String CLAIMED = "collectionJobClaimed";
  static final String DELIVERED = "collectionJobDelivered";
  static final String ENDED = "collectionJobEnded";

  /** Who may have evidence collected; checked again when a job runs, days after it was planned. */
  static final Set<Role> MAY_COLLECT =
      Set.of(Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.PRODUCT_OWNER);

  /** What the collector needs for one job; {@code capability} is null for a check. */
  record Assignment(
      String provider, String baseUrl, String resource, String capability, String credential) {

    @Override
    public String toString() {
      return "Assignment[" + provider + ", " + capability + "]"; // never the credential
    }
  }

  /** The form to post the file with, or null when nothing changed since the last run. */
  record Delivery(Map<String, String> fields) {

    Delivery {
      fields = fields == null ? null : Map.copyOf(fields);
    }
  }

  private final ConnectionStore store;
  private final Catalogue catalogue;
  private final CollectedEvidence evidence;
  private final Members members;
  private final EnvelopeEncryptor encryptor;
  private final AuditLog audit;

  CollectionSteps(
      ConnectionStore store,
      Catalogue catalogue,
      CollectedEvidence evidence,
      Members members,
      EnvelopeEncryptor encryptor,
      AuditLog audit) {
    this.store = store;
    this.catalogue = catalogue;
    this.evidence = evidence;
    this.members = members;
    this.encryptor = encryptor;
    this.audit = audit;
  }

  /** What to do, or empty after ending a job that may not run any more. */
  @Transactional
  public Optional<Assignment> prepare(UUID jobId, PipelineCaller caller) {
    Job job = open(jobId);
    Connection connection = store.connection(job.connectionId()).orElseThrow();
    Plan plan = job.planId() == null ? null : store.plan(job.planId()).orElseThrow();
    String obstacle = obstacle(job, connection, plan);
    if (obstacle != null) {
      end(jobId, obstacle, caller);
      return Optional.empty();
    }
    byte[] secret = store.secret(connection.id()).orElseThrow();
    String credential =
        new String(
            encryptor.decrypt(secret, ConnectionService.purpose(connection.id())),
            StandardCharsets.UTF_8);
    record(CLAIMED, jobId, caller, Map.of("connectionId", connection.id().toString()));
    return Optional.of(
        new Assignment(
            connection.provider(),
            connection.baseUrl(),
            connection.resource(),
            plan == null ? null : plan.capability(),
            credential));
  }

  private String obstacle(Job job, Connection connection, Plan plan) {
    if ("revoked".equals(connection.status())) {
      return "connection_revoked";
    }
    boolean allowed =
        members
            .activeMember(job.requestedBy())
            .filter(m -> m.canAccessProduct(connection.productId()))
            .filter(m -> m.roles().stream().anyMatch(MAY_COLLECT::contains))
            .isPresent();
    if (!allowed) {
      return "access_ended";
    }
    if (plan == null) {
      return null;
    }
    if (!plan.active()) {
      return "plan_ended";
    }
    Optional<CollectedEvidence.Target> target = evidence.target(plan.assessmentId());
    if (target.isEmpty() || target.get().closed()) {
      return "assessment_closed";
    }
    if (!evidence.notAssessed(plan.assessmentId(), plan.requirementIds()).isEmpty()) {
      return "requirement_not_assessed";
    }
    return null;
  }

  /** The collector has a file with this checksum: announce it, unless it says nothing new. */
  @Transactional
  public Delivery deliver(
      UUID jobId,
      String sha256,
      long sizeBytes,
      int notRead,
      String collectorVersion,
      PipelineCaller caller) {
    Job job = store.lockJob(jobId).orElseThrow(ApiException::notFound);
    if (job.planId() == null) {
      throw refused();
    }
    boolean repeated = "checking".equals(job.status()) && sha256.equals(job.resultSha256());
    if (!repeated && !"claimed".equals(job.status())) {
      throw refused();
    }
    Plan plan = store.plan(job.planId()).orElseThrow();
    Connection connection = store.connection(job.connectionId()).orElseThrow();
    if (!repeated) {
      // Reading can take minutes, in which an access or an assessment may have ended.
      String obstacle = obstacle(job, connection, plan);
      if (obstacle != null) {
        end(jobId, obstacle, caller);
        return new Delivery(null);
      }
      if (job.scheduled()
          && plan.evidenceId() != null
          && evidence.unchanged(
              plan.evidenceId(), plan.assessmentId(), plan.requirementIds(), sha256)) {
        store.succeed(jobId, collectorVersion, sha256, notRead, true);
        record(ENDED, jobId, caller, Map.of("status", "succeeded", "unchanged", "true"));
        return new Delivery(null);
      }
    }
    Catalogue.Capability capability =
        catalogue.capability(connection.provider(), plan.capability()).orElseThrow();
    Map<String, String> fields =
        evidence.announce(
            new CollectedEvidence.Result(
                jobId,
                false,
                plan.assessmentId(),
                plan.requirementIds(),
                job.requestedBy(),
                plan.capability().replace('.', '-').replace('_', '-') + ".json",
                sizeBytes,
                plan.evidenceId()));
    if (!repeated) {
      store.checking(
          jobId,
          capability.scanResult() ? "T3_automated_scanner" : "T4_direct_system_api",
          collectorVersion,
          sha256,
          notRead);
      record(
          DELIVERED, jobId, caller, Map.of("sha256", sha256, "notRead", String.valueOf(notRead)));
    }
    return new Delivery(fields);
  }

  /** The check of a connection worked. */
  @Transactional
  public void checked(UUID jobId, String collectorVersion, PipelineCaller caller) {
    Job job = open(jobId);
    if (job.planId() != null) {
      throw refused();
    }
    store.succeed(jobId, collectorVersion, null, null, false);
    record(ENDED, jobId, caller, Map.of("status", "succeeded"));
  }

  @Transactional
  public void fail(UUID jobId, String error, PipelineCaller caller) {
    Job job = store.lockJob(jobId).orElseThrow(ApiException::notFound);
    // Once the file has arrived, its checks decide how the job ends.
    if (!"claimed".equals(job.status())
        && !("checking".equals(job.status()) && evidence.awaited(jobId))) {
      throw refused();
    }
    end(jobId, error, caller);
  }

  private void end(UUID jobId, String error, PipelineCaller caller) {
    store.fail(jobId, error);
    record(ENDED, jobId, caller, Map.of("status", "failed", "error", error));
  }

  private Job open(UUID jobId) {
    Job job = store.lockJob(jobId).orElseThrow(ApiException::notFound);
    if (!"claimed".equals(job.status())) {
      throw refused();
    }
    return job;
  }

  static ApiException refused() {
    return ApiException.conflict("JOB_ENDED", "The job does not wait for this");
  }

  private void record(String action, UUID jobId, PipelineCaller caller, Map<String, String> more) {
    Map<String, String> details = new HashMap<>(more);
    details.put("identity", caller.identity().id());
    details.put("certificateSha256", caller.certificateSha256());
    audit.record(action, AuditOutcome.SUCCESS, "collection_job", jobId.toString(), details);
  }
}
