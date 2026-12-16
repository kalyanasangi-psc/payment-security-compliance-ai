package com.psc.core.shared.persistence;

import java.time.Duration;
import java.util.Objects;

/**
 * Per-session PostgreSQL limits that a connection pool applies to every new connection (increment
 * 1.7 L1; scheduler-separation debt). They bound how long one statement may run, how long it may
 * wait for a lock and how long a session may sit idle inside a transaction, so a job or request
 * waiting on a lock fails instead of holding its thread and connection.
 *
 * <p>Set by the pool, not by {@code ALTER ROLE}: migrations run as {@code psc_owner}, which has
 * {@code NOCREATEROLE} and cannot change other roles' defaults. Role-level defaults for deployed
 * databases follow in IaC (1.7); a session value set here overrides a role default either way. The
 * SQL is built from numbers only, never from configuration text.
 *
 * <p>A lock wait that exceeds {@link #lockTimeout} fails with SQLSTATE 55P03 (answered 409 {@code
 * CONCURRENT_UPDATE}); a statement that exceeds {@link #statementTimeout} fails with 57014.
 */
public record SessionLimits(
    Duration statementTimeout, Duration lockTimeout, Duration idleInTransactionTimeout) {

  /** Upper bound for any limit: a longer value would no longer bound anything useful. */
  static final Duration MAX = Duration.ofMinutes(10);

  /** Start of every {@link #initSql()}; lets a pool be checked for the limits. */
  static final String SQL_PREFIX = "SET statement_timeout = ";

  static final Duration MIN_STATEMENT = Duration.ofSeconds(1);
  static final Duration MIN_LOCK = Duration.ofMillis(100);
  static final Duration MIN_IDLE = Duration.ofSeconds(5);

  public SessionLimits {
    Objects.requireNonNull(statementTimeout, "statementTimeout");
    Objects.requireNonNull(lockTimeout, "lockTimeout");
    Objects.requireNonNull(idleInTransactionTimeout, "idleInTransactionTimeout");
    requireBounded("statement timeout", statementTimeout, MIN_STATEMENT);
    requireBounded("lock timeout", lockTimeout, MIN_LOCK);
    requireBounded("idle-in-transaction timeout", idleInTransactionTimeout, MIN_IDLE);
    if (lockTimeout.compareTo(statementTimeout) > 0) {
      throw new IllegalArgumentException(
          "lock timeout " + lockTimeout + " exceeds statement timeout " + statementTimeout);
    }
  }

  private static void requireBounded(String name, Duration value, Duration min) {
    // 0 would disable the limit in PostgreSQL. The minimums also catch a unit-less value meant as
    // seconds (Spring reads "30" as 30 ms), which would otherwise fail nearly every statement.
    if (value.compareTo(min) < 0 || value.compareTo(MAX) > 0) {
      throw new IllegalArgumentException(
          name + " must be between " + min + " and " + MAX + ": " + value);
    }
  }

  /**
   * The pool's connection-init SQL: three session-level {@code SET} commands (not {@code SET
   * LOCAL}), values in milliseconds. Built from validated numbers only, never from configuration
   * text. PgJDBC sends the three commands in one execute.
   */
  public String initSql() {
    return SQL_PREFIX
        + statementTimeout.toMillis()
        + "; SET lock_timeout = "
        + lockTimeout.toMillis()
        + "; SET idle_in_transaction_session_timeout = "
        + idleInTransactionTimeout.toMillis();
  }
}
