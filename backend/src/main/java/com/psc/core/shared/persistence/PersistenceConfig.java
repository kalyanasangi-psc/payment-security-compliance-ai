package com.psc.core.shared.persistence;

import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** Tenant-aware transaction manager (scheduling: {@link SchedulingConfig}). */
@Configuration
@EnableTransactionManagement
public class PersistenceConfig {

  @Bean
  TenantAwareTransactionManager transactionManager(DataSource dataSource) {
    // The pool the application's transactions use must carry the session limits (1.7 L1), even if
    // the bean was renamed or replaced.
    SessionLimitsPostProcessor.requireApplied(dataSource);
    return new TenantAwareTransactionManager(dataSource);
  }

  /**
   * Session limits for the {@code psc_app} pool ({@link SessionLimits}); static: a post-processor.
   */
  @Bean
  static SessionLimitsPostProcessor sessionLimitsPostProcessor(Environment environment) {
    return new SessionLimitsPostProcessor(
        new SessionLimits(
            duration(environment, "psc.db.statement-timeout"),
            duration(environment, "psc.db.lock-timeout"),
            duration(environment, "psc.db.idle-in-transaction-timeout")));
  }

  private static Duration duration(Environment environment, String key) {
    Duration value = environment.getProperty(key, Duration.class);
    if (value == null) {
      throw new IllegalStateException(key + " is not configured");
    }
    return value;
  }
}
