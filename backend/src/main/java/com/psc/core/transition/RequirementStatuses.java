package com.psc.core.transition;

import java.util.List;
import java.util.UUID;

/** Public API of the transition module for the assessment module. */
public interface RequirementStatuses {

  /**
   * Deterministic coverage counters of a version (FR-COV-02); not an official score.
   *
   * @param evidenceRequested requirements not approved as not applicable whose evidence was
   *     requested or received
   */
  record Counts(
      int total,
      int applicable,
      int notApplicable,
      int conditionallyApplicable,
      int undetermined,
      int pendingNotApplicable,
      int unassessed,
      int outstandingGaps,
      int satisfiedWithBlockedTest,
      int testsRequired,
      int testsAwaitingAuthorization,
      int testsInProgress,
      int satisfiedWithoutTest,
      int evidenceRequested) {}

  /**
   * Creates one status row per assessable requirement of the version's pinned pack version, with
   * initial values. Returns the number of rows.
   */
  int enumerate(UUID versionId);

  Counts counts(UUID versionId);

  /** Requirement ids whose applicability is still undetermined (lifecycle predicates). */
  List<String> undetermined(UUID versionId, int limit);

  /**
   * Requirements, except approved as not applicable, for which nobody requested or received
   * evidence, nor recorded with a reason that it is missing.
   */
  List<String> evidenceNotRequested(UUID versionId);

  /**
   * The results of a version as a whole.
   *
   * @param fingerprint changes with every change of any requirement status
   * @param findings number of requirements per finding, in the order of the catalogue
   */
  record Results(String fingerprint, java.util.Map<String, Integer> findings) {

    public Results {
      findings = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(findings));
    }
  }

  Results results(UUID versionId);

  /** Whether the version has this requirement. */
  boolean tracks(UUID versionId, String requirementId);

  /** The latest proposal of a finding: why, on which evidence, by whom. */
  record Conclusion(
      String rationale,
      List<UUID> evidenceIds,
      String source,
      UUID author,
      java.time.OffsetDateTime createdAt,
      String proposedValue,
      String resultingValue,
      Original original) {

    /** What a reviewer approved; null when nobody had to approve the conclusion. */
    public record Original(String rationale, String source) {}

    public Conclusion {
      evidenceIds = List.copyOf(evidenceIds);
    }
  }

  /** The latest conclusion per requirement id; requirements without one are left out. */
  java.util.Map<String, Conclusion> conclusions(UUID versionId);

  /**
   * A requirement with a result that stands: called not applicable, or concluded, whether or not a
   * second person approved it.
   *
   * @param dimension {@code applicability} or {@code finding}
   */
  record Decided(
      String requirementId, String dimension, String value, java.time.OffsetDateTime changedAt) {

    /** True if it was decided anew after this moment. */
    public boolean decidedAfter(java.time.OffsetDateTime moment) {
      return changedAt != null && changedAt.isAfter(moment);
    }
  }

  /** In catalogue order; {@code changedAt} is when somebody last concluded on it. */
  List<Decided> decided(UUID versionId);

  /** Who may not confirm that such a decision still holds (G15). */
  java.util.Set<UUID> conflicted(UUID versionId, String requirementId, String dimension);

  /** The reasons given for the present applicability per requirement id, where there are any. */
  java.util.Map<String, Conclusion.Original> applicabilityReasons(UUID versionId);

  /** Every requirement status of a version in catalogue order ({@code requirementStatus}). */
  List<java.util.Map<String, Object>> export(UUID versionId, int versionNo);
}
