package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Port of the testing module: which tests a requirement needs could not be done, so that a {@code
 * blocked} finding can cite one (G14), and which were done again after a moment (G11).
 */
public interface TestRecords {

  /** True when a test the requirement needs is recorded as blocked. */
  boolean requiredTestBlocked(UUID versionId, String requirementId);

  /** The Core-recorded blocked test a {@code blocked} finding refers to, if any. */
  Optional<UUID> blockedTest(UUID versionId, String requirementId);

  /**
   * A test the pack asks for, seen from a repair.
   *
   * @param evidenceIds the results of the runs that began after the moment and are done
   * @param permittedPlan the plan it can be started from now, or null
   */
  record Retest(String testId, String objective, Set<UUID> evidenceIds, UUID permittedPlan) {

    public Retest {
      evidenceIds = Set.copyOf(evidenceIds);
    }

    /** Only a result that was named as proof is looked at by everybody who decides. */
    public boolean shownBy(Set<UUID> proof) {
      return evidenceIds.stream().anyMatch(proof::contains);
    }
  }

  /**
   * The tests the pack has for the requirement, whether or not the requirement needs one now.
   *
   * @param until when a run had to be over to count, or null for now
   */
  List<Retest> retests(
      VersionContext version, String requirementId, OffsetDateTime since, OffsetDateTime until);
}
