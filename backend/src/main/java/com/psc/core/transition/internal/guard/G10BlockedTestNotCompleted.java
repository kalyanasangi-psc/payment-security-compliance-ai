package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.TESTING;

import java.util.Optional;

/** G10: a blocked test is never counted as completed. */
public final class G10BlockedTestNotCompleted implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    if (c.proposal().is(TESTING, "completed") && "blocked".equals(c.current().testing())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G10_BLOCKED_NOT_COMPLETED", "A blocked test is never completed"));
    }
    return Optional.empty();
  }
}
