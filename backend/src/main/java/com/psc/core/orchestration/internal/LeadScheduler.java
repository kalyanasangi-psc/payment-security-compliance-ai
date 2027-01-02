package com.psc.core.orchestration.internal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** A scheduler of its own: a slow AI service delays no other job. */
@Configuration(value = "leadSchedulerConfig", proxyBeanMethods = false)
class LeadScheduler {

  static final String NAME = "leadScheduler";

  @Bean(NAME)
  ThreadPoolTaskScheduler leadScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("ai-lead-");
    return scheduler;
  }
}
