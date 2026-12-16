package com.psc.core.shared.persistence;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;

/**
 * Database guards raise {@code psc:<reason>} (triggers and definer functions). This maps such a
 * failure to its reason so callers can answer with a stable problem code; anything else is rethrown
 * as is.
 */
public final class DatabaseRefusals {

  private static final Pattern REASON = Pattern.compile("psc:([a-z_]+)");

  private DatabaseRefusals() {}

  /** True when a CHECK constraint refused the write (SQLSTATE 23514). */
  public static boolean checkViolation(DataAccessException e) {
    Throwable cause = e.getMostSpecificCause();
    return cause instanceof java.sql.SQLException sql && "23514".equals(sql.getSQLState());
  }

  /** SQLSTATE of a lock wait that exceeded {@code lock_timeout} (or a NOWAIT lock). */
  public static final String LOCK_NOT_AVAILABLE = "55P03";

  /** Cause-chain depth searched for a SQLSTATE; guards against cyclic cause chains. */
  private static final int MAX_DEPTH = 16;

  /**
   * True when a lock could not be acquired in time: SQLSTATE 55P03, which Spring's default
   * translator leaves uncategorized, or a deadlock or serialization failure that it translates to
   * {@code PessimisticLockingFailureException}. The caller may retry (increment 1.7 L1).
   */
  public static boolean lockNotAvailable(Throwable e) {
    return e instanceof org.springframework.dao.PessimisticLockingFailureException
        || LOCK_NOT_AVAILABLE.equals(sqlState(e));
  }

  /** The first SQLSTATE in the cause chain, or null. */
  public static String sqlState(Throwable e) {
    Throwable t = e;
    for (int depth = 0; t != null && depth < MAX_DEPTH; depth++, t = t.getCause()) {
      if (t instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return null;
  }

  public static Optional<String> reason(DataAccessException e) {
    Throwable cause = e.getMostSpecificCause();
    String message = cause == null ? null : cause.getMessage();
    if (message == null) {
      return Optional.empty();
    }
    Matcher m = REASON.matcher(message);
    return m.find() ? Optional.of(m.group(1)) : Optional.empty();
  }
}
