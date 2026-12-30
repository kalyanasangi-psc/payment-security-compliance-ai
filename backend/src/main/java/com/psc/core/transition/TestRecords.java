package com.psc.core.transition;

import java.util.Optional;
import java.util.UUID;

/**
 * Port of the testing module: which tests a requirement needs could not be done, so that a {@code
 * blocked} finding can cite one (G14).
 */
public interface TestRecords {

  /** True when a test the requirement needs is recorded as blocked. */
  boolean requiredTestBlocked(UUID versionId, String requirementId);

  /** The Core-recorded blocked test a {@code blocked} finding refers to, if any. */
  Optional<UUID> blockedTest(UUID versionId, String requirementId);
}
