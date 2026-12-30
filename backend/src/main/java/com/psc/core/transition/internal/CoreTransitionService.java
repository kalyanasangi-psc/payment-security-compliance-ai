package com.psc.core.transition.internal;

import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.CoreTransitions;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.MeasureTransitions;
import com.psc.core.transition.TestingTransitions;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.CurrentStatus;
import com.psc.core.transition.internal.guard.Proposal;
import com.psc.core.transition.internal.guard.Source;
import com.psc.core.transition.internal.persistence.StatusStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link CoreTransitions} and {@link MeasureTransitions}: proposals of other modules through {@link
 * TransitionService}.
 */
@Service
class CoreTransitionService implements CoreTransitions, TestingTransitions, MeasureTransitions {

  /** Collection values that accepted evidence moves forward. */
  private static final Set<String> BEFORE_COLLECTION = Set.of("not_requested", "requested");

  private static final Set<String> COLLECTED = Set.of("partially_collected", "collected");

  /** Findings that were not made on evidence. */
  private static final Set<String> WITHOUT_EVIDENCE =
      Set.of("not_assessed", "assessment_in_progress", "not_applicable", "missing_evidence");

  private static final String WITHDRAWN =
      "Evidence accepted from a linked assessment was withdrawn";

  private final StatusStore store;
  private final TransitionService transitions;
  private final EvidenceFacts evidence;

  CoreTransitionService(StatusStore store, TransitionService transitions, EvidenceFacts evidence) {
    this.store = store;
    this.transitions = transitions;
    this.evidence = evidence;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean tracks(UUID versionId, String requirementId) {
    return store.read(versionId, requirementId).isPresent();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean expectsEvidence(UUID versionId, String requirementId) {
    return store
        .read(versionId, requirementId)
        .filter(s -> !"not_applicable".equals(s.applicability()))
        .isPresent();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void lock(VersionContext version, String requirementId) {
    if (store.lockVersionShared(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    store.lockRow(version.versionId(), requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean recordEvidenceRequested(
      VersionContext version, String requirementId, UUID requestedBy) {
    lock(version, requirementId);
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (!"not_requested".equals(current.evidenceCollection())) {
      return false;
    }
    transitions.propose(
        "recordEvidenceRequested",
        version,
        requirementId,
        new Proposal(
            Dimension.EVIDENCE_COLLECTION,
            "requested",
            "Evidence requested from a member",
            List.of(),
            Source.CORE,
            requestedBy,
            List.of(),
            false),
        current.rowVersion(),
        null);
    return true;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean recordEvidenceCollected(
      VersionContext version, String requirementId, List<UUID> evidenceIds) {
    // Only evidence already mapped to this requirement on this version (review 1.5b M3).
    Set<UUID> mapped =
        evidence
            .basis(version.versionId(), requirementId)
            .map(EvidenceFacts.EvidenceBasis::evidenceIds)
            .orElse(Set.of());
    if (evidenceIds.isEmpty() || !mapped.containsAll(evidenceIds)) {
      throw ApiException.conflict(
          "EVIDENCE_NOT_MAPPED", "The evidence is not mapped to the requirement");
    }
    // Lock order as everywhere: the version (shared), then its row. The row lock serialises
    // concurrent Core writes for the same requirement (re-review item 4).
    lock(version, requirementId);
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (!BEFORE_COLLECTION.contains(current.evidenceCollection())) {
      return false;
    }
    transitions.propose(
        "recordEvidenceCollected",
        version,
        requirementId,
        new Proposal(
            Dimension.EVIDENCE_COLLECTION,
            "partially_collected",
            "Evidence accepted by the content pipeline",
            evidenceIds,
            Source.CORE,
            null,
            List.of(),
            false),
        current.rowVersion(),
        null);
    return true;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean recordTesting(
      VersionContext version, String requirementId, String value, String reason) {
    lock(version, requirementId);
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (value.equals(current.testing())) {
      return false;
    }
    transitions.propose(
        "recordTesting",
        version,
        requirementId,
        new Proposal(
            Dimension.TESTING, value, reason, List.of(), Source.CORE, null, List.of(), false),
        current.rowVersion(),
        null);
    return true;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordTestingUnblocked(VersionContext version, String requirementId) {
    lock(version, requirementId);
    if (store
        .read(version.versionId(), requirementId)
        .filter(s -> "blocked".equals(s.testing()))
        .isPresent()) {
      recordTesting(version, requirementId, "planned", "No test is blocked any more");
    }
  }

  @Override
  public boolean recordEvidenceAnswered(
      VersionContext version, String requirementId, UUID recordedBy) {
    return judgeAgain(
        "recordEvidenceAnswered",
        "New answers were recorded for the evidence",
        version,
        requirementId,
        recordedBy);
  }

  @Override
  public boolean recordEvidenceWithdrawn(
      VersionContext version, String requirementId, boolean requested) {
    lock(version, requirementId);
    CurrentStatus before =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    // A conclusion of any kind goes with the evidence it was made on, also "not satisfied".
    boolean reopened =
        !WITHOUT_EVIDENCE.contains(before.finding())
            && store.restsOnLostEvidence(version.versionId(), requirementId);
    if (reopened) {
      withdrawn(Dimension.FINDING, "assessment_in_progress", version, requirementId);
    }
    if ("closed".equals(before.remediation())
        && !transitions.repaired(version.versionId(), requirementId)) {
      withdrawn(Dimension.REMEDIATION, "none", version, requirementId);
    }
    boolean none =
        evidence
            .basis(version.versionId(), requirementId)
            .map(b -> b.evidenceIds().isEmpty())
            .orElse(true);
    if (none && COLLECTED.contains(before.evidenceCollection())) {
      withdrawn(
          Dimension.EVIDENCE_COLLECTION,
          requested ? "requested" : "not_requested",
          version,
          requirementId);
    }
    return judgeAgain("recordEvidenceWithdrawn", WITHDRAWN, version, requirementId, null)
        || reopened;
  }

  /** Core's own step: whoever withdrew the evidence concluded nothing, and is in the audit log. */
  private void withdrawn(
      Dimension dimension, String value, VersionContext version, String requirementId) {
    // Like recordRemediation past the check for people, who change the measure instead.
    transitions.apply(
        "recordEvidenceWithdrawn",
        version,
        requirementId,
        new Proposal(dimension, value, WITHDRAWN, List.of(), Source.CORE, null, List.of(), false),
        store.read(version.versionId(), requirementId).orElseThrow().rowVersion(),
        null);
  }

  private boolean judgeAgain(
      String action, String reason, VersionContext version, String requirementId, UUID by) {
    lock(version, requirementId);
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if ("not_validated".equals(current.evidenceValidation())) {
      return false;
    }
    transitions.propose(
        action,
        version,
        requirementId,
        new Proposal(
            Dimension.EVIDENCE_VALIDATION,
            "not_validated",
            reason,
            List.of(),
            Source.CORE,
            by,
            List.of(),
            false),
        current.rowVersion(),
        null);
    return true;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<UUID> recordRemediation(
      VersionContext version,
      String requirementId,
      String value,
      String reason,
      List<UUID> evidenceIds,
      UUID author) {
    lock(version, requirementId);
    CurrentStatus current =
        store.read(version.versionId(), requirementId).orElseThrow(ApiException::notFound);
    if (value.equals(current.remediation())) {
      return Optional.empty();
    }
    return Optional.ofNullable(
        transitions
            .apply(
                "recordRemediation",
                version,
                requirementId,
                new Proposal(
                    Dimension.REMEDIATION,
                    value,
                    reason,
                    evidenceIds,
                    Source.HUMAN,
                    author,
                    List.of(),
                    false),
                current.rowVersion(),
                null)
            .reviewId());
  }
}
