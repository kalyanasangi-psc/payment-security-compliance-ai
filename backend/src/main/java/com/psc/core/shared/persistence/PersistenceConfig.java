package com.psc.core.shared.persistence;

import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** Tenant-aware transaction manager (scheduling: {@link SchedulingConfig}). */
@Configuration
@EnableTransactionManagement
public class PersistenceConfig {

  @Bean
  TenantAwareTransactionManager transactionManager(DataSource dataSource) {
    return new TenantAwareTransactionManager(dataSource);
  }
}
