package com.psc.core.shared.persistence;

import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** Tenant-aware transaction manager and scheduled housekeeping. */
@Configuration
@EnableTransactionManagement
@EnableScheduling
public class PersistenceConfig {

  @Bean
  TenantAwareTransactionManager transactionManager(DataSource dataSource) {
    return new TenantAwareTransactionManager(dataSource);
  }
}
