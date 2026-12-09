package com.psc.core.transition.internal.guard;

import java.util.Locale;

/** Who proposed a value. Only Core writes testing and evidence collection (G14). */
public enum Source {
  HUMAN,
  RULE,
  AI,
  CORE,
  REVIEW;

  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }
}
