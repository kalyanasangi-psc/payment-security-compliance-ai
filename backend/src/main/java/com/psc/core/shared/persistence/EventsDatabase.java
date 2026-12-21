package com.psc.core.shared.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.function.Function;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The outbox relay's and the local event queue's own database access as {@code psc_events} (V22;
 * security review of V21, M2): a small pool and transaction manager that are not Spring's default
 * ones, so the customer-facing role {@code psc_app} cannot run the relay and queue functions, and
 * queue work never joins a tenant transaction. Lazy and holding no idle connections, so an unused
 * context costs no database connection. The password is required: Core refuses to start without it,
 * so events are never left unrelayed without a trace.
 */
@Component
public class EventsDatabase implements DisposableBean {

  private final HikariDataSource dataSource;
  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;

  public EventsDatabase(
      @Value("${spring.datasource.url}") String url,
      @Value("${psc.events.db.user:psc_events}") String user,
      @Value("${psc.events.db.password:}") String password,
      @Value("${psc.events.db.statement-timeout:30s}") Duration statementTimeout,
      @Value("${psc.events.db.lock-timeout:5s}") Duration lockTimeout,
      @Value("${psc.events.db.idle-in-transaction-timeout:30s}") Duration idleTimeout,
      Environment environment) {
    if (password == null || password.isBlank()) {
      throw new IllegalStateException(
          "psc.events.db.password (PSC_DB_EVENTS_PASSWORD) is required for the outbox relay");
    }
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url);
    config.setUsername(user);
    config.setPassword(password);
    config.setPoolName("psc-events");
    // One per event-scheduler thread plus one, so a slow purge never starves a dispatch (review
    // L2).
    config.setMaximumPoolSize(3);
    config.setMinimumIdle(0);
    config.setIdleTimeout(Duration.ofSeconds(30).toMillis());
    config.setConnectionTimeout(10_000);
    // Lazy in local and test (cached contexts hold no connection); elsewhere one connection is
    // checked at start-up, so a wrong password or a missing role or grant fails fast (review L1).
    boolean lazy = environment.acceptsProfiles(Profiles.of("local | test"));
    config.setInitializationFailTimeout(lazy ? -1 : 1);
    config.addDataSourceProperty("ApplicationName", "psc-events");
    // Bounded statements, lock waits and idle transactions on every session (1.7 L1).
    config.setConnectionInitSql(
        new SessionLimits(statementTimeout, lockTimeout, idleTimeout).initSql());
    this.dataSource = new HikariDataSource(config);
    this.jdbc = JdbcClient.create(dataSource);
    this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * Runs {@code work} in a transaction of its own on the events pool. Refused inside an open
   * transaction (review L3): queue work never commits apart from, or holds a second connection
   * beside, a tenant transaction.
   */
  public <T> T inTransaction(Function<JdbcClient, T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("events-pool work cannot run inside an open transaction");
    }
    return transactions.execute(status -> work.apply(jdbc));
  }

  @Override
  public void destroy() {
    dataSource.close();
  }
}
