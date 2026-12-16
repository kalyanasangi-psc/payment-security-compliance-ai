package com.psc.core.shared.persistence;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * The default scheduler for {@code @Scheduled} jobs that name none (housekeeping purges, review
 * expiry, admin session purges).
 *
 * <p>Declared explicitly (security review 1.5d M1): Spring Boot's own default backs off as soon as
 * any {@code TaskScheduler} bean exists, and Spring then routes un-named jobs to the only one left,
 * which with audit batching enabled was the single audit-batch thread. A job that needs isolation
 * from these (the audit batcher, agent-run expiry with its HTTP cancels, the pack-admin role guard)
 * names a scheduler of its own.
 *
 * <p>The schedulers are built directly, so Spring Boot's {@code spring.task.scheduling.*}
 * properties and customizers do not apply to them. As with Boot's default, running tasks are not
 * awaited at shutdown.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class SchedulingConfig {

  /** The bean name Spring resolves for {@code @Scheduled} jobs that name no scheduler. */
  public static final String DEFAULT =
      ScheduledAnnotationBeanPostProcessor.DEFAULT_TASK_SCHEDULER_BEAN_NAME;

  /** Two threads: one stalled job (a purge waiting on a lock) does not stop the others. */
  static final int POOL_SIZE = 2;

  @Bean(DEFAULT)
  ThreadPoolTaskScheduler taskScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(POOL_SIZE);
    scheduler.setThreadNamePrefix("psc-scheduling-");
    return scheduler;
  }
}
