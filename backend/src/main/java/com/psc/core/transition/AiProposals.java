package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * AI-sourced requirement status proposals for the agent-run module (increment 1.6a, ADR-0025,
 * ADR-0018 rev 3). Every proposal goes through the transition service with source {@code ai}: the
 * pinned rules, guards G1-G14 (G6 citations, G8 missing evidence, G13 vocabulary among them),
 * history, outbox and audit. The author is the run's initiating principal, so the initiator, like
 * the uploaders of cited evidence, may not accept the result (G15). Only the agent-run module calls
 * this (ArchUnit).
 */
public interface AiProposals {

  /** Dimensions an AI may propose (applicability and finding). */
  Set<Dimension> DIMENSIONS = Set.of(Dimension.APPLICABILITY, Dimension.FINDING);

  /** The transition verdict ({@code TransitionVerdict} without the ETag). */
  record Outcome(
      String verdict, String resultingValue, UUID reviewId, List<Map<String, String>> violations) {

    public Outcome {
      violations = List.copyOf(violations);
    }
  }

  /**
   * Proposes {@code value} for {@code dimension} inside the caller's transaction.
   *
   * @param action audit action name
   * @param evidenceIds cited evidence (already checked to be the requirement's own)
   * @param citedRequirements cited catalogue requirement ids (G6)
   * @param author the run's initiating principal
   */
  Outcome propose(
      String action,
      VersionContext version,
      String requirementId,
      Dimension dimension,
      String value,
      String rationale,
      List<UUID> evidenceIds,
      List<String> citedRequirements,
      UUID author);

  /** True when the requirement is enumerated on the version (a status row exists). */
  boolean tracks(UUID versionId, String requirementId);
}
