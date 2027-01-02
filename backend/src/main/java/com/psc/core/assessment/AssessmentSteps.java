package com.psc.core.assessment;

import java.util.UUID;

/**
 * The next step of an assessment Core leads (ADR-0025 amendment 9): the same service, conditions
 * and guards as for a person, in the name of the bound one. Only for the orchestration module
 * (ArchUnit).
 */
public interface AssessmentSteps {

  /**
   * Takes a step of the version and from the state the caller saw; otherwise 409 or 412, as for a
   * person. A new version that took its place is not led until a person says so. Inside the
   * caller's transaction.
   */
  void take(UUID assessmentId, UUID versionId, String from, String to, String rationale);
}
