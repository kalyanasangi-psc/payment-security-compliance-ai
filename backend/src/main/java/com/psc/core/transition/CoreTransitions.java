package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.UUID;

/**
 * Core-sourced status writes for other modules (G14: dimensions humans and rules may not propose).
 * Every write goes through the transition service with its guards, history, audit and outbox
 * (ADR-0025). Callers run inside a transaction of the version's tenant.
 */
public interface CoreTransitions {

  /** True when the requirement is enumerated (has a status row) on the version. */
  boolean tracks(UUID versionId, String requirementId);

  /** True when the requirement is enumerated and not approved as not applicable. */
  boolean expectsEvidence(UUID versionId, String requirementId);

  /**
   * Row-locks the requirement's status for the rest of the transaction, after the version's shared
   * lock. Callers that insert rows referencing the status (foreign keys take a key-share lock) lock
   * it first, in requirement-id order, so concurrent writers serialise instead of deadlocking.
   */
  void lock(VersionContext version, String requirementId);

  /**
   * Records that evidence for the requirement was requested: {@code evidence_collection} moves from
   * {@code not_requested} to {@code requested}; other values stay. True when the value changed.
   */
  boolean recordEvidenceRequested(VersionContext version, String requirementId, UUID requestedBy);

  /**
   * Records that accepted evidence is mapped to the requirement: {@code evidence_collection} moves
   * from {@code not_requested} or {@code requested} to {@code partially_collected}. Other values
   * are left unchanged (evidence planning decides when collection is complete). The evidence ids
   * must be a non-empty subset of the evidence mapped to the requirement on the version (409
   * EVIDENCE_NOT_MAPPED otherwise). Returns true when the value changed.
   */
  boolean recordEvidenceCollected(
      VersionContext version, String requirementId, List<UUID> evidenceIds);

  /**
   * Records that a person answered what evidence of the requirement shows. Evidence that was judged
   * already is to be judged again ({@code not_validated}), which also reopens a Satisfied finding.
   * True when the value changed.
   */
  boolean recordEvidenceAnswered(VersionContext version, String requirementId, UUID recordedBy);

  /**
   * Evidence accepted from a linked assessment no longer belongs to the requirement: conclusions
   * made on it, a repair it proved and the judgement of the evidence are open again. True if a
   * conclusion or judgement was.
   *
   * @param requested whether a request for evidence of the requirement is still open
   */
  boolean recordEvidenceWithdrawn(VersionContext version, String requirementId, boolean requested);
}
