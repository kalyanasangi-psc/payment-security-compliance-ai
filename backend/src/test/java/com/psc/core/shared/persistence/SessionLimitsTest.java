package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** Validation and SQL of {@link SessionLimits}, and how the post-processor applies them. */
class SessionLimitsTest {

  private static final SessionLimits LIMITS =
      new SessionLimits(Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(60));

  @Test
  void initSqlSetsSessionScopedMilliseconds() {
    assertThat(LIMITS.initSql())
        .isEqualTo(
            "SELECT set_config('statement_timeout', '30000', false),"
                + " set_config('lock_timeout', '5000', false),"
                + " set_config('idle_in_transaction_session_timeout', '60000', false)");
  }

  @Test
  void refusesValuesThatWouldDisableOrNotBoundAnything() {
    Duration s = Duration.ofSeconds(30);
    assertThatThrownBy(() -> new SessionLimits(Duration.ZERO, Duration.ZERO, s))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(s, Duration.ofNanos(10), s))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(s, Duration.ofSeconds(-1), s))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(Duration.ofMinutes(11), s, s))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(s, s, Duration.ofHours(1)))
        .isInstanceOf(IllegalArgumentException.class);
    // Below the minimums: a unit-less "30" (read as 30 ms) is refused rather than applied.
    assertThatThrownBy(() -> new SessionLimits(Duration.ofMillis(30), Duration.ofMillis(30), s))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(s, Duration.ofMillis(99), s))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(s, s, Duration.ofSeconds(4)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SessionLimits(null, s, s))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void refusesALockTimeoutLongerThanTheStatementTimeout() {
    assertThatThrownBy(() ->
            new SessionLimits(Duration.ofSeconds(5), Duration.ofSeconds(6), Duration.ofSeconds(60)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exceeds statement timeout");
  }

  @Test
  void postProcessorSetsTheInitSqlOnTheApplicationPoolOnly() {
    SessionLimitsPostProcessor processor = new SessionLimitsPostProcessor(LIMITS);
    try (HikariDataSource app = new HikariDataSource();
        HikariDataSource other = new HikariDataSource()) {
      processor.postProcessAfterInitialization(app, SessionLimitsPostProcessor.DATA_SOURCE);
      processor.postProcessAfterInitialization(other, "somethingElse");
      assertThat(app.getConnectionInitSql()).isEqualTo(LIMITS.initSql());
      assertThat(other.getConnectionInitSql()).isNull();
    }
  }

  @Test
  void theTransactionManagersPoolMustCarryTheLimits() {
    try (HikariDataSource bare = new HikariDataSource();
        HikariDataSource limited = new HikariDataSource()) {
      assertThatThrownBy(() -> SessionLimitsPostProcessor.requireApplied(bare))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(
              () -> SessionLimitsPostProcessor.requireApplied(Mockito.mock(DataSource.class)))
          .isInstanceOf(IllegalStateException.class);
      SessionLimitsPostProcessor.apply(limited, LIMITS);
      SessionLimitsPostProcessor.requireApplied(limited);
    }
  }

  @Test
  void lockNotAvailableIsFoundInTheCauseChainOnly() {
    var timeout =
        new org.springframework.jdbc.UncategorizedSQLException(
            "task", "SELECT 1", new java.sql.SQLException("lock timeout", "55P03"));
    assertThat(DatabaseRefusals.lockNotAvailable(new RuntimeException(timeout))).isTrue();
    assertThat(
            DatabaseRefusals.lockNotAvailable(
                new org.springframework.dao.CannotAcquireLockException("deadlock")))
        .isTrue();
    assertThat(
            DatabaseRefusals.lockNotAvailable(
                new org.springframework.jdbc.UncategorizedSQLException(
                    "task", "SELECT 1", new java.sql.SQLException("cancel", "57014"))))
        .isFalse();
    // A cyclic cause chain ends the search instead of looping.
    RuntimeException a = new RuntimeException("a");
    RuntimeException b = new RuntimeException("b", a);
    a.initCause(b);
    assertThat(DatabaseRefusals.sqlState(a)).isNull();
  }

  @Test
  void postProcessorRefusesANonHikariPoolOrOtherInitSql() {
    SessionLimitsPostProcessor processor = new SessionLimitsPostProcessor(LIMITS);
    DataSource plain = Mockito.mock(DataSource.class);
    assertThatThrownBy(() ->
            processor.postProcessAfterInitialization(plain, SessionLimitsPostProcessor.DATA_SOURCE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Hikari");
    try (HikariDataSource app = new HikariDataSource()) {
      app.setConnectionInitSql("SET statement_timeout = 0");
      assertThatThrownBy(() ->
              processor.postProcessAfterInitialization(app, SessionLimitsPostProcessor.DATA_SOURCE))
          .isInstanceOf(IllegalStateException.class);
      assertThat(app.getConnectionInitSql()).isEqualTo("SET statement_timeout = 0");
    }
  }
}
