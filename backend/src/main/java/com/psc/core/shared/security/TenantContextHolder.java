package com.psc.core.shared.security;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Holds the {@link TenantContext} of the current thread.
 *
 * <p>Only the identity-access module binds a context (enforced by an ArchUnit rule); everything
 * else reads it. The tenant-aware transaction manager copies it into the database session.
 */
public final class TenantContextHolder {

  private static final ThreadLocal<TenantContext> CURRENT = new ThreadLocal<>();
  private static final ThreadLocal<Boolean> ABSENT = new ThreadLocal<>();

  private TenantContextHolder() {}

  public static Optional<TenantContext> current() {
    return Optional.ofNullable(CURRENT.get());
  }

  /** The current context, or an {@link IllegalStateException} when none is bound. */
  public static TenantContext require() {
    TenantContext context = CURRENT.get();
    if (context == null) {
      throw new IllegalStateException("no tenant context bound");
    }
    return context;
  }

  /** Binds a context for the duration of {@code work}; restores the previous one afterwards. */
  public static <T> T callAs(TenantContext context, Supplier<T> work) {
    TenantContext previous = CURRENT.get();
    CURRENT.set(context);
    try {
      return work.get();
    } finally {
      restore(previous);
    }
  }

  /**
   * Like {@link #callAs}, for a person who is not there: Core does the work in their name. Every
   * audit event written meanwhile says so.
   */
  public static <T> T callForAbsent(TenantContext context, Supplier<T> work) {
    ABSENT.set(true);
    try {
      return callAs(context, work);
    } finally {
      ABSENT.remove();
    }
  }

  /** Whether Core works here in the name of a person who is not there. */
  public static boolean forAbsent() {
    return ABSENT.get() != null;
  }

  /** System binding (no user) used only during sign-in to read the IdP's tenant. */
  public static <T> T callInTenant(UUID tenantId, Supplier<T> work) {
    return callAs(
        new TenantContext(tenantId, Optional.empty(), Optional.empty(), Set.of(), false, Set.of()),
        work);
  }

  /** Binds a context for the rest of the request; the caller must call {@link #clear()}. */
  public static void bind(TenantContext context) {
    CURRENT.set(context);
  }

  public static void clear() {
    CURRENT.remove();
    ABSENT.remove();
  }

  private static void restore(TenantContext previous) {
    if (previous == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(previous);
    }
  }
}
