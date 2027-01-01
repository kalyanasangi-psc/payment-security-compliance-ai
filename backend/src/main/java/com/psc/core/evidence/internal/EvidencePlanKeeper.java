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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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

  /** How many ids the audit trail names. */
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
    // One at a time, so that nobody plans by an applicability that another is just changing.
    store.lockPlan(versionId);
    Map<String, String> applicability = store.applicability(versionId);
    Set<Key> stored =
        store.entries(versionId).stream().map(e -> key(e.entry())).collect(Collectors.toSet());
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
            // Also what was missing by an error and is now repaired.
            "addedFor",
                named(added == 0 ? List.of() : missing.stream().map(p -> p.key().label()).toList()),
            "cancelled", named(requirements(changed, "cancelled")),
            "restored", named(requirements(changed, "planned"))));
  }

  @Override
  public List<String> missing(UUID versionId) {
    if (!store.planned(versionId)) {
      return List.of();
    }
    Map<String, String> applicability = store.applicability(versionId);
    EvidencePlanStore.Version version = store.version(versionId);
    String standard = standard(version);
    // Compared with the catalogue, so that a requirement without a status counts as missing too,
    // and as a whole, so that an entry which says something else than the pack is none.
    Map<Key, NewEntry> expected = new LinkedHashMap<>();
    expected(version).forEach(p -> expected.put(p.key(), entry(p, standard)));
    Set<NewEntry> planned = new HashSet<>();
    List<Key> wrong = new ArrayList<>();
    for (Planned e : store.entries(versionId)) {
      if (!e.entry().equals(expected.get(key(e.entry())))) {
        wrong.add(key(e.entry()));
      } else if ("planned".equals(e.state())) {
        planned.add(e.entry());
      }
    }
    return Stream.concat(
            expected.entrySet().stream()
                .filter(e -> !planned.contains(e.getValue()))
                .map(Map.Entry::getKey),
            wrong.stream())
        .filter(k -> !NOT_APPLICABLE.equals(applicability.get(k.requirementId())))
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
    String standard = standard(version);
    return store.insert(versionId, missing.stream().map(p -> entry(p, standard)).toList());
  }

  private String standard(EvidencePlanStore.Version version) {
    PackCatalogue.ReportBasis basis = catalogue.reportBasis(version.packVersionId());
    return text((basis.standardName() + " " + basis.standardVersion()).strip());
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

  private static Key key(NewEntry e) {
    return new Key(e.requirementId(), e.procedureId(), e.definitionId());
  }

  private static List<String> requirements(List<Change> changes, String state) {
    return changes.stream()
        .filter(c -> c.state().equals(state))
        .map(Change::requirementId)
        .toList();
  }

  private static String named(List<String> all) {
    List<String> ids = all.stream().distinct().sorted().toList();
    return String.join(",", ids.subList(0, Math.min(NAMED, ids.size())))
        + (ids.size() > NAMED ? " and " + (ids.size() - NAMED) + " more" : "");
  }
}
