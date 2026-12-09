package com.psc.core.identityaccess;

import java.util.Map;

/**
 * Public identity API: verifies the {@code X-Step-Up-Assertion} of a step-up operation (ADR-0032).
 * The digest is recomputed from {@code body}, which must be exactly the JSON the client sent.
 */
public interface StepUp {

  /**
   * Verifies the assertion for this action, resource and body inside the caller's transaction, or
   * throws 403 STEP_UP_REQUIRED / STEP_UP_INVALID. Returns step-up evidence for the audit details.
   */
  Map<String, String> verify(
      String action, String resourceType, String resourceId, Object body, String assertionHeader);
}
