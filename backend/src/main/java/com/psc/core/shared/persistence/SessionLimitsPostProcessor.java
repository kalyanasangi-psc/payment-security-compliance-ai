package com.psc.core.shared.persistence;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Applies {@link SessionLimits} to the application's {@code psc_app} pool (the {@code dataSource}
 * bean) before it opens its first connection. Fails start-up when that pool is not Hikari or
 * already has different connection-init SQL, so the limits can never be dropped silently.
 */
final class SessionLimitsPostProcessor implements BeanPostProcessor {

  static final String DATA_SOURCE = "dataSource";

  private final SessionLimits limits;

  SessionLimitsPostProcessor(SessionLimits limits) {
    this.limits = limits;
  }

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (!DATA_SOURCE.equals(beanName) || !(bean instanceof DataSource)) {
      return bean;
    }
    if (!(bean instanceof HikariDataSource hikari)) {
      throw new IllegalStateException(
          "session limits need the Hikari pool; dataSource is " + bean.getClass().getName());
    }
    apply(hikari, limits);
    return bean;
  }

  /** Fails unless {@code dataSource} is a Hikari pool whose init SQL is a session-limits SQL. */
  static void requireApplied(DataSource dataSource) {
    if (!(dataSource instanceof HikariDataSource hikari)
        || hikari.getConnectionInitSql() == null
        || !hikari.getConnectionInitSql().startsWith(SessionLimits.SQL_PREFIX)) {
      throw new IllegalStateException(
          "the application DataSource has no session limits (SessionLimits, increment 1.7 L1)");
    }
  }

  /** Sets the init SQL; refuses other init SQL already configured. */
  static void apply(HikariDataSource hikari, SessionLimits limits) {
    String sql = limits.initSql();
    String existing = hikari.getConnectionInitSql();
    if (existing != null && !existing.isBlank() && !existing.equals(sql)) {
      throw new IllegalStateException(
          "dataSource already has connection-init SQL; session limits would replace it");
    }
    hikari.setConnectionInitSql(sql);
  }
}
