package com.psc.core.transition;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Port: independent verification records and AI run initiators (increment 1.6). Phase 1 has
 * neither, so G5 escalates every critical Satisfied proposal.
 */
public interface Verifications {

  /** A recorded independent verification of the requirement's conclusion, if any. */
  Optional<UUID> verificationFor(UUID versionId, String requirementId);

  /** Users who initiated AI runs that produced the requirement's current proposal (G15). */
  Set<UUID> runInitiators(UUID versionId, String requirementId);
}
