package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.FINDING;

import java.util.Optional;

/**
 * G14: testing and evidence collection are written only by Core; a requirement whose required test
 * is blocked cannot be Satisfied; a {@code blocked} finding must reference a Core-recorded blocked
 * test.
 */
public final class G14CoreRecordedTesting implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (!p.dimension().proposable() && p.source() != Source.CORE) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G14_CORE_ONLY_DIMENSION", "This dimension is written only by Core"));
    }
    if (p.is(FINDING, "satisfied")
        && ("blocked".equals(c.current().testing()) || c.requiredTestBlocked())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G14_BLOCKED_TEST", "A requirement with a blocked test is not Satisfied"));
    }
    if (p.is(FINDING, "blocked") && c.blockedTest().isEmpty()) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G14_NO_BLOCKED_TEST",
              "A blocked finding must reference a Core-recorded blocked test"));
    }
    return Optional.empty();
  }
}
