package com.psc.core.commoncontrols.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commoncontrols.internal.persistence.ControlStore;
import com.psc.core.commoncontrols.internal.persistence.ControlStore.Place;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.PackVersion;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Assessments of several standards for the same product and environment, side by side. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LinkService {

  /** One standard's own result; never added up with another one. */
  record LinkedView(
      UUID assessmentId,
      String name,
      String packId,
      String packVersion,
      String lifecycleState,
      boolean closed,
      boolean linked,
      int total,
      int satisfied,
      int notSatisfied,
      int open,
      int notApplicable) {}

  record LinkedViews(
      LinkedView current, List<LinkedView> items, Boolean sampleControls, String label) {

    LinkedViews {
      items = List.copyOf(items);
    }
  }

  private static final String LABEL = "internal_readiness_not_official_score";

  private final ControlStore store;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final RequirementStatuses statuses;
  private final AuditLog audit;

  LinkService(
      ControlStore store,
      VersionLookup versions,
      PackCatalogue catalogue,
      RequirementStatuses statuses,
      AuditLog audit) {
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.audit = audit;
  }

  LinkedViews list(UUID assessmentId) {
    VersionContext current = visible(assessmentId);
    Place place = store.place(assessmentId).orElseThrow(ApiException::notFound);
    String packId = pack(current).packId();
    Set<UUID> linked = new HashSet<>(store.linked(assessmentId));
    List<LinkedView> items = new ArrayList<>();
    for (Place beside : store.beside(place)) {
      VersionContext other = versions.current(beside.assessmentId()).orElseThrow();
      boolean isLinked = linked.contains(beside.assessmentId());
      // Another standard only; a cancelled assessment is no candidate.
      if (isLinked
          || (!pack(other).packId().equals(packId)
              && !"cancelled".equals(other.lifecycleState()))) {
        items.add(view(beside, other, isLinked));
      }
    }
    return new LinkedViews(view(place, current, false), items, store.sample().orElse(null), LABEL);
  }

  LinkedViews link(UUID assessmentId, UUID otherId) {
    VersionContext one = visible(assessmentId);
    VersionContext other = visible(otherId);
    Place a = store.place(assessmentId).orElseThrow(ApiException::notFound);
    Place b = store.place(otherId).orElseThrow(ApiException::notFound);
    // The database checks the same independently (V39).
    if (assessmentId.equals(otherId)
        || !a.productId().equals(b.productId())
        || !a.environmentId().equals(b.environmentId())
        || pack(one).packId().equals(pack(other).packId())) {
      throw new ApiException(
          HttpStatus.UNPROCESSABLE_CONTENT,
          "LINK_NOT_POSSIBLE",
          "Only assessments of different standards for the same product and environment are linked");
    }
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    if (!store.link(assessmentId, otherId, me)) {
      throw ApiException.conflict("ALREADY_LINKED", "These assessments are linked already");
    }
    record("linkAssessments", assessmentId, otherId);
    return list(assessmentId);
  }

  void unlink(UUID assessmentId, UUID otherId) {
    visible(assessmentId);
    visible(otherId);
    if (!store.unlink(assessmentId, otherId)) {
      throw ApiException.notFound();
    }
    record("unlinkAssessments", assessmentId, otherId);
  }

  private LinkedView view(Place place, VersionContext version, boolean linked) {
    PackVersion pack = pack(version);
    Map<String, Integer> findings = statuses.results(version.versionId()).findings();
    int total = findings.values().stream().mapToInt(Integer::intValue).sum();
    int satisfied = findings.getOrDefault("satisfied", 0);
    int notSatisfied = findings.getOrDefault("not_satisfied", 0);
    int notApplicable = findings.getOrDefault("not_applicable", 0);
    return new LinkedView(
        place.assessmentId(),
        place.name(),
        pack.packId(),
        pack.packVersion(),
        version.lifecycleState(),
        version.immutable(),
        linked,
        total,
        satisfied,
        notSatisfied,
        total - satisfied - notSatisfied - notApplicable,
        notApplicable);
  }

  /** Identity only, so that a pack that fails its check can still be listed. */
  private PackVersion pack(VersionContext version) {
    return catalogue.pinned(version.packVersionId()).orElseThrow().version();
  }

  private VersionContext visible(UUID assessmentId) {
    return versions
        .current(assessmentId)
        .filter(v -> TenantContextHolder.require().canAccessProduct(v.productId()))
        .orElseThrow(ApiException::notFound);
  }

  private void record(String action, UUID assessmentId, UUID otherId) {
    audit.record(
        action,
        AuditOutcome.SUCCESS,
        "assessment",
        assessmentId.toString(),
        Map.of("linkedAssessmentId", otherId.toString()));
  }
}
