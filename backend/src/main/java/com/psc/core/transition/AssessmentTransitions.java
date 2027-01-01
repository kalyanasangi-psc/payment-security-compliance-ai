package com.psc.core.transition;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.UUID;

/**
 * The only way to change the lifecycle of an assessment version or its scope (ADR-0025 section 2,
 * FR-GRD-06). Every call checks the guardrails and conditions itself and writes in the caller's
 * transaction; the database refuses these changes from anywhere else (V45). Callers check who may
 * see the assessment and what the client's If-Match says.
 */
public interface AssessmentTransitions {

  /** A step: {@code action} is the operation named in the audit trail. */
  record Step(String action, VersionContext version, String to, String rationale) {}

  /**
   * Takes a step if its conditions hold, otherwise lists what is missing. {@code before} runs when
   * they do, before the version may become unchangeable.
   */
  void take(Step step, Runnable before);

  /**
   * Makes the next version from an approved request and closes the one it takes the place of.
   * Returns its number.
   */
  int createNext(NextVersion next);

  /** {@code reviewId} is the approved request; it says which version and which pack version. */
  record NextVersion(
      UUID reviewId, UUID newVersionId, String rulesRuntime, String pinsJson, String reason) {}

  /** A scope decision for one component; {@code agentRunId} is set for a proposal of the AI. */
  record ScopeProposal(
      VersionContext version,
      String component,
      String category,
      String decision,
      String justification,
      UUID agentRunId,
      String citationsJson) {}

  /** Checks and records a scope decision; an exclusion waits for a second person. */
  UUID propose(ScopeProposal proposal);

  /** What the second person decided about an exclusion. */
  void decide(UUID versionId, UUID scopeDecisionId, UUID reviewId, boolean approve);
}
