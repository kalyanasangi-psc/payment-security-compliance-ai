package com.psc.core.shared.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Function;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The admin side's own database access as {@code psc_admin} (ADR-0034 §6): a small pool and
 * transaction manager that are not Spring's default ones, so application code can never reach the
 * operator and admin tables through the customer-facing role {@code psc_app}, and admin work never
 * joins a tenant transaction.
 */
@Component
public class AdminDatabase implements DisposableBean {

  private final HikariDataSource dataSource;
  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;

  public AdminDatabase(
      @Value("${spring.datasource.url}") String url,
      @Value("${psc.admin.db.user:psc_admin}") String user,
      @Value("${psc.admin.db.password:}") String password,
      @Value("${psc.admin.db.statement-timeout}") java.time.Duration statementTimeout,
      @Value("${psc.admin.db.lock-timeout}") java.time.Duration lockTimeout,
      @Value("${psc.admin.db.idle-in-transaction-timeout}") java.time.Duration idleTimeout) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url);
    config.setUsername(user);
    config.setPassword(password);
    config.setPoolName("psc-admin");
    config.setMaximumPoolSize(4);
    config.setMinimumIdle(0);
    config.setConnectionTimeout(10_000);
    // Lazy: without a password the admin listener fails closed on first use, not at startup.
    config.setInitializationFailTimeout(-1);
    config.addDataSourceProperty("ApplicationName", "psc-admin");
    // Bounded statements, lock waits and idle transactions on every admin session (1.7 L1).
    config.setConnectionInitSql(
        new SessionLimits(statementTimeout, lockTimeout, idleTimeout).initSql());
    this.dataSource = new HikariDataSource(config);
    this.jdbc = JdbcClient.create(dataSource);
    this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    this.configured = !password.isBlank();
  }

  private final boolean configured;

  /** True when the admin role's password is configured (the admin listener can work). */
  public boolean configured() {
    return configured;
  }

  /** A JdbcTemplate on the admin pool (admin session store, review 1.3c M1). */
  public org.springframework.jdbc.core.JdbcTemplate jdbcTemplate() {
    return new org.springframework.jdbc.core.JdbcTemplate(dataSource);
  }

  /** The admin pool's transaction template (joins an open admin transaction). */
  public TransactionTemplate transactionTemplate() {
    return transactions;
  }

  /** Runs {@code work} in one admin transaction. */
  public <T> T inTransaction(Function<JdbcClient, T> work) {
    requireConfigured();
    return transactions.execute(s -> work.apply(jdbc));
  }

  /**
   * The connection of the admin transaction open on this thread (from {@link #inTransaction}), for
   * components that must join it; fails when none is open. The caller must not commit, roll back or
   * close it.
   */
  public Connection joined() {
    requireConfigured();
    if (!org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(
        dataSource)) {
      throw new IllegalStateException("no admin transaction is open");
    }
    return org.springframework.jdbc.datasource.DataSourceUtils.getConnection(dataSource);
  }

  /** True when an admin transaction (from {@link #inTransaction}) is open on this thread. */
  public boolean transactionOpen() {
    return configured
        && org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(
            dataSource);
  }

  /** A raw connection for components that manage their own transactions (pack operator). */
  public Connection connection() throws SQLException {
    requireConfigured();
    return dataSource.getConnection();
  }

  private void requireConfigured() {
    if (!configured) {
      throw new IllegalStateException("psc.admin.db.password is not configured");
    }
  }

  @Override
  public void destroy() {
    dataSource.close();
  }
}
