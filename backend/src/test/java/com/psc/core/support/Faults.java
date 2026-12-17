package com.psc.core.support;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;

/**
 * Fault injection for the gate 21 recovery suite (test only, no new dependencies): row locks held
 * from a side session so a request blocks at a known point, and {@code pg_terminate_backend} from
 * the Testcontainers superuser to kill the blocked request's database connection mid-transaction.
 */
public final class Faults {

  private Faults() {}

  /** A row lock held by a superuser transaction until {@link #close()} rolls it back. */
  public static final class Held implements AutoCloseable {
    private final Connection connection;

    private Held(Connection connection) {
      this.connection = connection;
    }

    @Override
    public void close() {
      try (connection) {
        connection.rollback();
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** Runs {@code sql} (a {@code SELECT ... FOR UPDATE}) and keeps its locks open. */
  public static Held lock(String sql, Object... args) {
    return open(false, sql, args);
  }

  /**
   * Runs a write (triggers off) in an open superuser transaction and keeps it uncommitted, so a
   * request that writes a conflicting key into a unique index waits for it.
   */
  public static Held hold(String sql, Object... args) {
    return open(true, sql, args);
  }

  private static Held open(boolean write, String sql, Object... args) {
    Connection c;
    try {
      c = Fixtures.superuser();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    boolean held = false;
    try {
      c.setAutoCommit(false);
      if (write) {
        try (PreparedStatement s =
            c.prepareStatement("SET LOCAL session_replication_role = replica")) {
          s.execute();
        }
      }
      try (PreparedStatement s = c.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          s.setObject(i + 1, args[i]);
        }
        boolean done;
        if (write) {
          done = s.executeUpdate() >= 1;
        } else {
          try (ResultSet rs = s.executeQuery()) {
            done = rs.next();
          }
        }
        if (!done) {
          throw new IllegalStateException("nothing locked or written: " + sql);
        }
      }
      held = true;
      return new Held(c);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    } finally {
      if (!held) {
        try {
          c.close();
        } catch (SQLException ignored) {
          // the connection is unusable; nothing to keep
        }
      }
    }
  }

  /**
   * Waits for a backend of {@code role} to wait on a lock and returns its pid (the oldest waiter:
   * callers block one request at a time). Must return well inside the role's lock timeout (5 s on
   * the app pool, 10 s on the admin pool).
   */
  public static int awaitLockWaiter(String role, Duration timeout) {
    Instant deadline = Instant.now().plus(timeout);
    while (Instant.now().isBefore(deadline)) {
      try (Connection c = Fixtures.superuser();
          PreparedStatement s =
              c.prepareStatement(
                  "SELECT pid FROM pg_stat_activity WHERE usename = ? AND wait_event_type = 'Lock'"
                      + " ORDER BY backend_start LIMIT 1")) {
        s.setString(1, role);
        try (ResultSet rs = s.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1);
          }
        }
        Thread.sleep(20);
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
    throw new AssertionError("no " + role + " backend waited on a lock within " + timeout);
  }

  /** Kills a backend: its transaction rolls back and its client sees a broken connection. */
  public static void terminate(int pid) {
    try (Connection c = Fixtures.superuser();
        PreparedStatement s = c.prepareStatement("SELECT pg_terminate_backend(?)")) {
      s.setInt(1, pid);
      try (ResultSet rs = s.executeQuery()) {
        if (!rs.next() || !rs.getBoolean(1)) {
          throw new AssertionError("backend " + pid + " was not terminated");
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }
}
