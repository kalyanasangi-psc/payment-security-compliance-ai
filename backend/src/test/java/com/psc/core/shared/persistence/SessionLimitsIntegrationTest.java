package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.IntegrationTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Session limits on PostgreSQL (increment 1.7 L1): both pools' sessions carry them; a lock wait and
 * a long statement fail within their limits; a housekeeping purge blocked by a lock fails instead
 * of holding its scheduler thread, and the next run succeeds once the lock is gone.
 *
 * <p>Short limits keep the test fast; production defaults are in {@code application.yml}. Its own
 * context (other limits) is closed afterwards, so its pools do not hold connection slots.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SessionLimitsIntegrationTest extends IntegrationTest {

  private static final Duration STATEMENT = Duration.ofMillis(1500);
  private static final Duration LOCK = Duration.ofMillis(400);
  private static final Duration IDLE = Duration.ofSeconds(20);

  /** Generous: connection set-up and JDBC round trips on a loaded CI machine. */
  private static final Duration MARGIN = Duration.ofSeconds(3);

  @DynamicPropertySource
  static void limits(DynamicPropertyRegistry registry) {
    registry.add("psc.db.statement-timeout", () -> STATEMENT.toMillis() + "ms");
    registry.add("psc.db.lock-timeout", () -> LOCK.toMillis() + "ms");
    registry.add("psc.db.idle-in-transaction-timeout", () -> IDLE.toSeconds() + "s");
    registry.add("psc.admin.db.statement-timeout", () -> "2500ms");
    registry.add("psc.admin.db.lock-timeout", () -> "700ms");
    registry.add("psc.admin.db.idle-in-transaction-timeout", () -> "25s");
    // A small pool: this context's connections come on top of the cached contexts' on the shared
    // PostgreSQL (two at a time are enough: the lock holder and the waiter).
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> "3");
    registry.add("spring.datasource.hikari.minimum-idle", () -> "0");
    // Keep the scheduled purge out of the way; the test calls it directly.
    registry.add("psc.housekeeping.interval", () -> "PT1H");
  }

  @Autowired DataSource dataSource;
  @Autowired AdminDatabase admin;
  @Autowired Housekeeping housekeeping;

  @Test
  void applicationSessionsCarryTheLimits() throws SQLException {
    try (Connection c = dataSource.getConnection()) {
      assertThat(c.getMetaData().getUserName()).isEqualTo("psc_app");
      assertThat(show(c, "statement_timeout")).isEqualTo("1500ms");
      assertThat(show(c, "lock_timeout")).isEqualTo("400ms");
      assertThat(show(c, "idle_in_transaction_session_timeout")).isEqualTo("20s");
    }
  }

  @Test
  void adminSessionsCarryTheirOwnLimits() throws SQLException {
    try (Connection c = admin.connection()) {
      assertThat(c.getMetaData().getUserName()).isEqualTo("psc_admin");
      assertThat(show(c, "statement_timeout")).isEqualTo("2500ms");
      assertThat(show(c, "lock_timeout")).isEqualTo("700ms");
      assertThat(show(c, "idle_in_transaction_session_timeout")).isEqualTo("25s");
    }
  }

  @Test
  void aLockWaitFailsWithinTheLockTimeout() throws SQLException {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    try (Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      try (Statement s = holder.createStatement()) {
        s.execute("SELECT pg_advisory_xact_lock(hashtextextended('session-limits-test', 0))");
      }
      long start = System.nanoTime();
      assertThatThrownBy(() ->
              jdbc.execute(
                  "SELECT pg_advisory_xact_lock(hashtextextended('session-limits-test', 0))"))
          .isInstanceOf(DataAccessException.class)
          .satisfies(e -> assertThat(DatabaseRefusals.sqlState(e)).isEqualTo("55P03"));
      assertThat(elapsed(start)).isLessThan(LOCK.plus(MARGIN));
      holder.rollback();
    }
  }

  @Test
  void aLongStatementFailsWithinTheStatementTimeout() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    long start = System.nanoTime();
    assertThatThrownBy(() -> jdbc.execute("SELECT pg_sleep(30)"))
        .isInstanceOf(DataAccessException.class)
        .satisfies(e -> assertThat(DatabaseRefusals.sqlState(e)).isEqualTo("57014"));
    Duration took = elapsed(start);
    assertThat(took).isGreaterThanOrEqualTo(STATEMENT.minusMillis(100));
    assertThat(took).isLessThan(STATEMENT.plus(MARGIN));
  }

  @Test
  void aBlockedPurgeFailsQuicklyAndTheNextRunSucceeds() throws SQLException {
    try (Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      try (Statement s = holder.createStatement()) {
        // SHARE conflicts with the purge's DELETE; psc_app may take it (it holds DELETE).
        s.execute("LOCK TABLE psc.oauth_login_request IN SHARE MODE");
      }
      long start = System.nanoTime();
      assertThatThrownBy(housekeeping::purge)
          .isInstanceOf(DataAccessException.class)
          .satisfies(e -> assertThat(DatabaseRefusals.sqlState(e)).isEqualTo("55P03"));
      assertThat(elapsed(start)).isLessThan(LOCK.plus(MARGIN));
      holder.rollback();
    }
    // Lock released: the next scheduled run (called directly here) completes.
    housekeeping.purge();
  }

  private static String show(Connection c, String setting) throws SQLException {
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("SHOW " + setting)) {
      rs.next();
      return rs.getString(1);
    }
  }

  private static Duration elapsed(long startNanos) {
    return Duration.ofNanos(System.nanoTime() - startNanos);
  }
}
