package com.psc.core.evidence.internal;

import com.psc.core.commercial.Quota;
import com.psc.core.commercial.Quotas;
import com.psc.core.evidence.CollectedEvidence;
import com.psc.core.evidence.UploadTarget;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore.NewUpload;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Upload;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link CollectedEvidence}: the upload of a collection job, in the job's tenant. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class CollectedEvidenceService implements CollectedEvidence {

  private static final Duration FORM_TTL = Duration.ofMinutes(5);
  private static final String JSON = "application/json";

  private final EvidenceStore store;
  private final EvidenceService evidence;
  private final VersionLookup versions;
  private final UploadTarget target;
  private final Quotas quotas;
  private final PackCatalogue catalogue;

  CollectedEvidenceService(
      EvidenceStore store,
      EvidenceService evidence,
      VersionLookup versions,
      UploadTarget target,
      Quotas quotas,
      PackCatalogue catalogue) {
    this.store = store;
    this.evidence = evidence;
    this.versions = versions;
    this.target = target;
    this.quotas = quotas;
    this.catalogue = catalogue;
  }

  @Override
  public Optional<Target> target(UUID assessmentId) {
    return versions.current(assessmentId).map(v -> new Target(v.productId(), v.immutable()));
  }

  @Override
  public Set<String> notAssessed(UUID assessmentId, List<String> requirementIds) {
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    Set<String> unknown = new HashSet<>(requirementIds);
    unknown.removeIf(id -> evidence.assessed(version, id));
    return unknown;
  }

  @Override
  public Set<String> notAccepted(UUID assessmentId, List<String> requirementIds, String provider) {
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    Set<String> rest = new HashSet<>(requirementIds);
    catalogue.evidenceDefinitions(version.packVersionId()).stream()
        .filter(d -> d.accepts(provider))
        .forEach(d -> d.requirementIds().forEach(rest::remove));
    return rest;
  }

  @Override
  public Map<String, String> announce(Result r) {
    Optional<Upload> before = uploadOf(r.jobId(), r.securityTest());
    Upload upload = before.orElse(null);
    if (upload == null) {
      VersionContext version =
          versions.current(r.assessmentId()).orElseThrow(ApiException::notFound);
      quotas.require(Quota.STORAGE, r.sizeBytes());
      // Evidence of an earlier version of the assessment stays as it was.
      UUID replaces =
          Optional.ofNullable(r.replacesEvidenceId())
              .flatMap(store::replaceable)
              .filter(e -> e.assessmentVersionId().equals(version.versionId()))
              .map(e -> r.replacesEvidenceId())
              .orElse(null);
      UUID id = UUID.randomUUID();
      store.insertUpload(
          new NewUpload(
              id,
              r.assessmentId(),
              version.versionId(),
              evidence.covering(r.requirementIds(), replaces, version),
              r.requestedBy(),
              EvidenceService.displayName(r.fileName()),
              JSON,
              r.sizeBytes(),
              TenantContextHolder.require().tenantId() + "/" + id + "/" + UUID.randomUUID(),
              null,
              r.securityTest() ? null : r.jobId(),
              r.securityTest() ? r.jobId() : null,
              replaces));
      upload = store.findUpload(id).orElseThrow();
    } else if (!"created".equals(upload.stage()) || upload.sizeBytes() != r.sizeBytes()) {
      throw ApiException.conflict(
          "UPLOAD_NOT_AWAITING", "The upload is no longer awaiting its file");
    }
    return target
        .presign(upload.objectKey(), upload.contentType(), upload.sizeBytes(), FORM_TTL)
        .fields();
  }

  @Override
  public boolean awaited(UUID jobId) {
    return uploadOf(jobId, false).filter(u -> "created".equals(u.stage())).isPresent();
  }

  @Override
  public boolean testAwaited(UUID jobId) {
    return uploadOf(jobId, true).filter(u -> "created".equals(u.stage())).isPresent();
  }

  private Optional<Upload> uploadOf(UUID jobId, boolean securityTest) {
    return (securityTest ? store.uploadOfTest(jobId) : store.uploadOfJob(jobId))
        .flatMap(store::findUpload);
  }

  @Override
  public boolean unchanged(
      UUID evidenceId, UUID assessmentId, List<String> requirementIds, String sha256) {
    UUID version = versions.current(assessmentId).map(VersionContext::versionId).orElse(null);
    return store
        .replaceable(evidenceId)
        .filter(r -> r.assessmentVersionId().equals(version))
        .filter(r -> sha256.equals(r.receivedSha256()))
        .filter(r -> r.requirementIds().containsAll(requirementIds))
        .isPresent();
  }
}
