package com.psc.core.orchestration.internal;

import java.time.Duration;

/**
 * What a led assessment waits for, and when Core looks again.
 *
 * @param code for the portal and {@code assessment_lead.waiting}
 * @param step the lifecycle state it concerns, or null
 */
record Wait(String code, String step, Duration again) {

  /** A run is going on, or the next one starts at once. */
  static final String AI_WORKING = "ai_working";

  /** The conditions of the next step are not met. */
  static final String CONDITIONS = "conditions";

  static final String RIGHTS_MISSING = "rights_missing";
  static final String ENDED = "ended";

  /** How soon a decision of a person is noticed. */
  private static final Duration PERSON = Duration.ofSeconds(15);

  static Wait now(String step) {
    return new Wait(AI_WORKING, step, Duration.ZERO);
  }

  static Wait ai(String step) {
    return new Wait(AI_WORKING, step, Duration.ofSeconds(3));
  }

  static Wait person(String code, String step) {
    return new Wait(code, step, PERSON);
  }

  static Wait later(String code, String step, Duration again) {
    return new Wait(code, step, again);
  }
}
