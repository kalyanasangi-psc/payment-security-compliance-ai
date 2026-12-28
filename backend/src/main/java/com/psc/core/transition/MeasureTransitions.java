package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What the findings module may do to a requirement's status: move the remediation dimension, and
 * nothing else (ADR-0025 amendment 3). Callers run inside a transaction of the version's tenant.
 */
public interface MeasureTransitions {

  /** True when the requirement is enumerated (has a status row) on the version. */
  boolean tracks(UUID versionId, String requirementId);

  /** Locks the version (shared) and then the requirement's status; refuses a closed version. */
  void lock(VersionContext version, String requirementId);

  /**
   * Moves the remediation status for the measure that tracks it. {@code closed} is what a reporter
   * asks for: the guard turns it into {@code closure_submitted} and raises a review (G11), whose id
   * is returned. The proposal is {@code author}'s, who may not decide that review (G15).
   */
  Optional<UUID> recordRemediation(
      VersionContext version,
      String requirementId,
      String value,
      String reason,
      List<UUID> evidenceIds,
      UUID author);
}
