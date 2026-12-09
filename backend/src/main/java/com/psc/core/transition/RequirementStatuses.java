package com.psc.core.transition;

import java.util.List;
import java.util.UUID;

/** Public API of the transition module for the assessment module. */
public interface RequirementStatuses {

  /** Deterministic coverage counters of a version (FR-COV-02); not an official score. */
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
      int testsInProgress) {}

  /**
   * Creates one status row per assessable requirement of the version's pinned pack version, with
   * initial values. Returns the number of rows.
   */
  int enumerate(UUID versionId);

  Counts counts(UUID versionId);

  /** Requirement ids whose applicability is still undetermined (lifecycle predicates). */
  List<String> undetermined(UUID versionId, int limit);

  /** Every requirement status of a version in catalogue order ({@code requirementStatus}). */
  List<java.util.Map<String, Object>> export(UUID versionId, int versionNo);
}
