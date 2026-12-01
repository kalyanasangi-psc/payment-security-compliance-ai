package com.psc.core.transition.internal.guard;

import java.util.Optional;

/** A deterministic compliance guardrail (LLD section 3.1). Empty result: the guard passes. */
public interface Guard {

  Optional<GuardResult> check(GuardContext context);
}
