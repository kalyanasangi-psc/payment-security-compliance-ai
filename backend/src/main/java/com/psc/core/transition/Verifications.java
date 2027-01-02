package com.psc.core.transition;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Port: who started the AI runs behind a requirement's conclusion (increment 1.6). */
public interface Verifications {

  /** Users who initiated AI runs that produced the requirement's current proposal (G15). */
  Set<UUID> runInitiators(UUID versionId, String requirementId);

  /**
   * The latest second opinion of the AI ({@code agree}, {@code disagree}, {@code insufficient}), if
   * it was given on today's evidence and answers. It is shown and never counts.
   */
  Optional<String> opinion(UUID versionId, String requirementId);

  /**
   * Whether no usable second opinion on this proposal exists: none was given after it, or the
   * latest one could not judge it. A person who approves it then says why.
   *
   * @param proposedAt when the AI made the proposal
   */
  boolean withoutOpinion(UUID versionId, String requirementId, OffsetDateTime proposedAt);
}
