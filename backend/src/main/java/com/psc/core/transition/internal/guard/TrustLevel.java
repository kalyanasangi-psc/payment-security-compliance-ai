package com.psc.core.transition.internal.guard;

/** Comparison of trust levels outside the guards; unknown levels never reach a minimum. */
public final class TrustLevel {

  private TrustLevel() {}

  public static boolean atLeast(String level, String minimum) {
    int required = Evidence.trust(minimum);
    return required >= 0 && Evidence.trust(level) >= required;
  }
}
