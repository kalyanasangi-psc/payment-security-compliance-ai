package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.UUID;

/**
 * The {@code testing} status of requirements, for the module that plans and runs security tests
 * (G14). Like {@link CoreTransitions}, inside a transaction of the version's tenant.
 */
public interface TestingTransitions {

  /** True when the requirement is enumerated (has a status row) on the version. */
  boolean tracks(UUID versionId, String requirementId);

  /** Records how far the security tests of the requirement are. True when the value changed. */
  boolean recordTesting(VersionContext version, String requirementId, String value, String reason);

  /**
   * Records that no test of the requirement is blocked any more, if one was: a blocked test never
   * counts as completed (G10), so this comes before a completion that was reached without it.
   */
  void recordTestingUnblocked(VersionContext version, String requirementId);
}
