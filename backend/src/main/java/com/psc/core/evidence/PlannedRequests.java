package com.psc.core.evidence;

import java.util.UUID;

/**
 * Evidence requests from the evidence plan in an assessment Core leads (ADR-0025 amendment 9), in
 * the name of the bound person. Only for the orchestration module (ArchUnit).
 */
public interface PlannedRequests {

  /**
   * Asks for the next pieces of evidence of the plan that nobody asked for, offered or recorded as
   * missing. A few at a time, each in the caller's transaction. Nothing for a version that is no
   * longer the current one: nobody had Core lead the one that took its place.
   *
   * @return how many it asked for; 0: nothing is left
   */
  int ask(UUID assessmentId, UUID versionId);

  /** Requests nobody has answered yet: neither collected nor blocked with a reason. */
  int open(UUID versionId);
}
