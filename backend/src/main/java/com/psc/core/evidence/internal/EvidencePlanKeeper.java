package com.psc.core.evidence.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.evidence.internal.PlannedEvidence.Key;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore.Change;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore.NewEntry;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore.Planned;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.transition.EvidencePlans;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link EvidencePlans}: the plan follows from the pinned pack and the requirement statuses alone.
 * It reads the statuses itself, because the transition module calls it.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class EvidencePlanKeeper implements EvidencePlans {

  /** Planning and every open state that follows it. */
  private static final Set<String> FROM_PLANNING =
      Set.of(
          "planning",
          "collection",
          "testing_authorization",
          "pending_test_results",
          "validation",
          "verification",
          "gap_analysis",
          "remediation",
          "reporting",
          "final_review");

  private static final String NOT_APPLICABLE = "not_applicable";

  /** How many requirements the audit trail names. */
  private static final int NAMED = 20;

  private final EvidencePlanStore store;
  private final PackCatalogue catalogue;
  private final AuditLog audit;

  EvidencePlanKeeper(EvidencePlanStore store, PackCatalogue catalogue, AuditLog audit) {
    this.store = store;
    this.catalogue = catalogue;
    this.audit = audit;
  }

  @Override
  public void prepare(UUID versionId) {
    if (!store.planned(versionId)) {
      reconcile(versionId);
    }
  }

  @Override
  public void reconcile(UUID versionId) {
    EvidencePlanStore.Version version = store.version(versionId);
    if (!store.planned(versionId)) {
      if (!FROM_PLANNING.contains(version.lifecycleState())) {
        return;
      }
      // Waits for somebody who plans the same version right now; what follows then sees their rows.
      store.start(versionId);
    }
    Map<String, String> applicability = store.applicability(versionId);
    Set<Key> stored = keys(store.entries(versionId));
    List<PlannedEvidence> missing =
        expected(version).stream()
            .filter(p -> !stored.contains(p.key()))
            .filter(p -> {
              String value = applicability.get(p.key().requirementId());
              return value != null && !NOT_APPLICABLE.equals(value);
            })
            .toList();
    int added = missing.isEmpty() ? 0 : add(versionId, version, missing);
    List<Change> changed = store.followApplicability(versionId);
    if (added == 0 && changed.isEmpty()) {
      return;
    }
    audit.record(
        "reconcileEvidencePlan",
        AuditOutcome.SUCCESS,
        "assessment_version",
        versionId.toString(),
        Map.of(
            "added", Integer.toString(added),
            "cancelled", requirements(changed, "cancelled"),
            "restored", requirements(changed, "planned")));
  }

  @Override
  public List<String> missing(UUID versionId) {
    if (!store.planned(versionId)) {
      return List.of();
    }
    Map<String, String> applicability = store.applicability(versionId);
    Set<Key> planned =
        keys(store.entries(versionId).stream().filter(e -> "planned".equals(e.state())).toList());
    // Compared with the catalogue, so that a requirement without a status counts as missing too.
    return expected(store.version(versionId)).stream()
        .map(PlannedEvidence::key)
        .filter(k -> !NOT_APPLICABLE.equals(applicability.get(k.requirementId())))
        .filter(k -> !planned.contains(k))
        .map(Key::label)
        .distinct()
        .toList();
  }

  private List<PlannedEvidence> expected(EvidencePlanStore.Version version) {
    return PlannedEvidence.of(
        catalogue.requirements(version.packVersionId()),
        catalogue.evidenceDefinitions(version.packVersionId()));
  }

  private int add(
      UUID versionId, EvidencePlanStore.Version version, List<PlannedEvidence> missing) {
    PackCatalogue.ReportBasis basis = catalogue.reportBasis(version.packVersionId());
    String standard = text((basis.standardName() + " " + basis.standardVersion()).strip());
    return store.insert(versionId, missing.stream().map(p -> entry(p, standard)).toList());
  }

  private static NewEntry entry(PlannedEvidence p, String standard) {
    EvidenceDefinition d = p.definition();
    return new NewEntry(
        p.ordinal(),
        p.key().requirementId(),
        p.key().procedureId(),
        p.key().definitionId(),
        standard,
        d == null ? null : text(d.evidenceType()),
        d == null ? List.of() : d.acceptableSources(),
        d == null ? List.of() : d.targetComponentTypes(),
        d == null ? List.of() : d.collectionMethods(),
        d == null ? null : text(d.frequency()),
        d == null ? null : text(d.coverage()),
        d == null || d.validityDays() < 1 ? null : d.validityDays(),
        d == null ? null : d.reviewRequired(),
        d == null ? null : text(d.reviewerRole()));
  }

  private static String text(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static Set<Key> keys(List<Planned> entries) {
    return entries.stream()
        .map(e -> new Key(e.requirementId(), e.procedureId(), e.definitionId()))
        .collect(Collectors.toCollection(HashSet::new));
  }

  private static String requirements(List<Change> changes, String state) {
    List<String> ids =
        changes.stream()
            .filter(c -> c.state().equals(state))
            .map(Change::requirementId)
            .distinct()
            .sorted()
            .toList();
    return String.join(",", ids.subList(0, Math.min(NAMED, ids.size())))
        + (ids.size() > NAMED ? " and " + (ids.size() - NAMED) + " more" : "");
  }
}
