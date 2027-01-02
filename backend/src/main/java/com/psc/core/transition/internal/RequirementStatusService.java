package com.psc.core.transition.internal;

import com.psc.core.transition.Guardrails;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.G09ScopeExclusionBasis;
import com.psc.core.transition.internal.guard.G12CompletionBlockers;
import com.psc.core.transition.internal.guard.G13RestrictedVocabulary;
import com.psc.core.transition.internal.guard.Violation;
import com.psc.core.transition.internal.persistence.StatusStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link RequirementStatuses} and {@link Guardrails} for the assessment module. */
@Service
class RequirementStatusService implements RequirementStatuses, Guardrails {

  private final StatusStore store;
  private final TransitionService transitions;
  private final VersionLookup versions;

  RequirementStatusService(
      StatusStore store, TransitionService transitions, VersionLookup versions) {
    this.store = store;
    this.transitions = transitions;
    this.versions = versions;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public int enumerate(UUID versionId) {
    return store.enumerate(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean tracks(UUID versionId, String requirementId) {
    return store.read(versionId, requirementId).isPresent();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Counts counts(UUID versionId) {
    return store.counts(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<String> undetermined(UUID versionId, int limit) {
    return store.undetermined(versionId, limit);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<String> evidenceNotRequested(UUID versionId) {
    return store.evidenceNotRequested(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Map<String, Object>> export(UUID versionId, int versionNo) {
    List<Map<String, Object>> all = new ArrayList<>();
    Integer afterOrdinal = null;
    String afterId = null;
    while (true) {
      List<StatusStore.StatusRow> page = store.page(versionId, afterOrdinal, afterId, 500);
      page.forEach(row -> all.add(TransitionController.view(row, versionNo)));
      if (page.size() < 500) {
        return all;
      }
      StatusStore.StatusRow last = page.get(page.size() - 1);
      afterOrdinal = last.ordinal();
      afterId = last.status().requirementId();
    }
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, Conclusion> conclusions(UUID versionId) {
    return store.conclusions(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Decided> decided(UUID versionId) {
    return store.decided(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public java.util.Set<UUID> conflicted(UUID versionId, String requirementId, String dimension) {
    return transitions.conflicted(versionId, requirementId, dimension);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, Conclusion.Original> applicabilityReasons(UUID versionId) {
    return store.applicabilityReasons(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Results results(UUID versionId) {
    Map<String, Integer> findings = new LinkedHashMap<>();
    StringBuilder states = new StringBuilder();
    for (Map<String, Object> status : export(versionId, 1)) {
      findings.merge(String.valueOf(status.get("finding")), 1, Integer::sum);
      states
          .append(status.get("requirementId"))
          .append(' ')
          .append(status.get("etag"))
          .append('\n');
    }
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(states.toString().getBytes(StandardCharsets.UTF_8));
      return new Results(HexFormat.of().formatHex(digest), findings);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public List<Map<String, String>> scopeDecision(String decision, String justification) {
    List<Violation> violations = new ArrayList<>();
    G09ScopeExclusionBasis.check(decision, justification, transitions.vocabulary())
        .ifPresent(violations::add);
    G13RestrictedVocabulary.check(justification, transitions.vocabulary())
        .ifPresent(violations::add);
    return violations.stream().map(Violation::asMap).toList();
  }

  @Override
  public List<Map<String, String>> freeText(String text) {
    return G13RestrictedVocabulary.check(text, transitions.vocabulary()).stream()
        .map(Violation::asMap)
        .toList();
  }

  @Override
  public List<Map<String, String>> entries(List<String> entries) {
    return G13RestrictedVocabulary.entries(entries, transitions.vocabulary()).stream()
        .map(Violation::asMap)
        .toList();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Map<String, String>> completionBlockers(
      UUID versionId, int liveReviewTasks, boolean packDefective) {
    List<Violation> blockers =
        new ArrayList<>(
            G12CompletionBlockers.check(store.counts(versionId), liveReviewTasks, packDefective));
    VersionContext version = versions.byId(versionId).orElseThrow();
    List<String> outdated =
        export(versionId, version.versionNo()).stream()
            .filter(s -> "satisfied".equals(s.get("finding")))
            .map(s -> String.valueOf(s.get("requirementId")))
            .filter(id -> !transitions.stillSufficient(version, id))
            .toList();
    if (!outdated.isEmpty()) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_EVIDENCE_OUTDATED",
              "The evidence is no longer sufficient for: " + String.join(", ", outdated)));
    }
    List<String> replaced = store.concludedOnReplacedEvidence(versionId);
    if (!replaced.isEmpty()) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_EVIDENCE_REPLACED",
              "Conclude again, the evidence was replaced or withdrawn: "
                  + String.join(", ", replaced)));
    }
    List<String> unconfirmed = new ArrayList<>(store.confirmationOutdated(versionId));
    unconfirmed.removeAll(replaced);
    if (!unconfirmed.isEmpty()) {
      blockers.add(
          new Violation(
              "GUARDRAIL_G12_CONFIRMATION_OUTDATED",
              "Conclude again, evidence or answers changed after the confirmation: "
                  + String.join(", ", unconfirmed)));
    }
    return blockers.stream().map(Violation::asMap).toList();
  }
}
