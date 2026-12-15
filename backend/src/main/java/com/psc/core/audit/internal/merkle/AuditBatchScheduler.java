package com.psc.core.audit.internal.merkle;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A scheduler of its own for the audit batcher, so a slow run never delays the application's other
 * scheduled jobs (review 1.3b L1). Jobs that name no scheduler run on {@code
 * SchedulingConfig.DEFAULT}, never here. The configuration class has a bean name of its own:
 * sharing {@link #NAME} with its bean method failed startup whenever batching was enabled.
 */
@Configuration(value = "auditBatchSchedulerConfig", proxyBeanMethods = false)
@ConditionalOnProperty(name = "psc.audit.batch.enabled", havingValue = "true")
class AuditBatchScheduler {

  static final String NAME = "auditBatchScheduler";

  @Bean(NAME)
  ThreadPoolTaskScheduler auditBatchScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("audit-batch-");
    return scheduler;
  }
}
