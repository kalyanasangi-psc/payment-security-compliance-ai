package com.psc.core.shared.security;

import java.util.Optional;

/** Request-scoped operator context; bound only by identity-access on the admin listener. */
public final class OperatorContextHolder {

  private static final ThreadLocal<OperatorContext> CURRENT = new ThreadLocal<>();

  private OperatorContextHolder() {}

  public static Optional<OperatorContext> current() {
    return Optional.ofNullable(CURRENT.get());
  }

  public static OperatorContext require() {
    return current().orElseThrow(() -> new IllegalStateException("no operator context bound"));
  }

  public static void bind(OperatorContext context) {
    CURRENT.set(context);
  }

  public static void clear() {
    CURRENT.remove();
  }
}
