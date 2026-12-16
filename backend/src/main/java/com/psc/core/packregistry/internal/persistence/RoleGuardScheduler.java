package com.psc.core.packregistry.internal.persistence;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A scheduler of its own for the {@link PackAdminRoleGuard} re-check, a security control: purges or
 * other jobs stalled on the default scheduler cannot stop it (security review of the scheduler
 * separation, L1). Built directly, so {@code spring.task.scheduling.*} does not apply to it.
 */
@Configuration(value = "roleGuardSchedulerConfig", proxyBeanMethods = false)
class RoleGuardScheduler {

  static final String NAME = "roleGuardScheduler";

  @Bean(NAME)
  ThreadPoolTaskScheduler roleGuardScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("role-guard-");
    return scheduler;
  }
}
