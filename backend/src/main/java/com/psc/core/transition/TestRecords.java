package com.psc.core.transition;

import java.util.Optional;
import java.util.UUID;

/**
 * Port: Core-recorded security test jobs (Phase 4). Phase 1 records no tests, so a {@code blocked}
 * finding can never cite one (G14).
 */
public interface TestRecords {

  /** True when a test the requirement needs is recorded as blocked. */
  boolean requiredTestBlocked(UUID versionId, String requirementId);

  /** The Core-recorded blocked test job a {@code blocked} finding refers to, if any. */
  Optional<UUID> blockedTest(UUID versionId, String requirementId);
}
