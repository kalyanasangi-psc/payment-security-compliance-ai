package com.psc.core.transition;

import com.psc.core.review.ReviewOutcomes;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Port: the measure that fixes a requirement's gap, implemented by the findings module (ADR-0025
 * amendment 3). The transition module decides whether its proof is enough.
 */
public interface ClosureEvidence {

  /**
   * A fix that was reported as done.
   *
   * @param openedAt when the measure opened; only what was handed in later proves the fix
   * @param evidenceIds the proof that was named
   * @param failedProof what an earlier report named that a reviewer rejected, and this one does not
   * @param reviewId the review it waits for
   */
  record Report(
      OffsetDateTime openedAt,
      OffsetDateTime reportedAt,
      Set<UUID> evidenceIds,
      Set<UUID> failedProof,
      UUID reviewId) {

    public Report {
      evidenceIds = Set.copyOf(evidenceIds);
      failedProof = Set.copyOf(failedProof);
    }
  }

  /**
   * An accepted repair. What was recorded about evidence from before it describes the earlier
   * state, and so does the proof of an attempt that a reviewer rejected: both no longer count.
   *
   * @param since when the measure opened
   */
  record Repair(OffsetDateTime since, Set<UUID> failedProof) {

    public Repair {
      failedProof = Set.copyOf(failedProof);
    }

    /** Whether evidence handed in at this moment still counts. */
    public boolean counts(UUID evidenceId, OffsetDateTime receivedAt) {
      return receivedAt.isAfter(since) && !failedProof.contains(evidenceId);
    }
  }

  /** The report that waits for a decision, if any. */
  Optional<Report> reported(UUID versionId, String requirementId);

  /** The repair that was accepted last, if any. */
  Optional<Repair> repair(UUID versionId, String requirementId);

  /** Whether a measure that is not closed governs the requirement's remediation status. */
  boolean tracked(UUID versionId, String requirementId);

  /** Who created or changed the open measure, was ever responsible for it or reported it (G15). */
  Set<UUID> involved(UUID versionId, String requirementId);

  /** What a reviewer needs to know of the measure and of the report that raised this review. */
  List<ReviewOutcomes.Detail> describe(UUID versionId, String requirementId, UUID reviewId);

  /** Records the decision on the report, in the transaction that changes the status. */
  void decided(
      UUID versionId, String requirementId, boolean accepted, String comment, UUID decidedBy);
}
