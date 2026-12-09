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
