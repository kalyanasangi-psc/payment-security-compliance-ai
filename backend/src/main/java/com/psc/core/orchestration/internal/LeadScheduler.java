package com.psc.core.orchestration.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** A scheduler of its own: a slow AI service delays no other job. */
@Configuration(value = "leadSchedulerConfig", proxyBeanMethods = false)
class LeadScheduler {

  static final String NAME = "leadScheduler";

  private static final Logger LOG = LoggerFactory.getLogger(LeadScheduler.class);

  @Bean(NAME)
  ThreadPoolTaskScheduler leadScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("ai-lead-");
    // Only the kind: a message could quote content. The assessment is looked at again when its
    // lease ends.
    scheduler.setErrorHandler(
        e -> LOG.error("Looking at led assessments failed: {}", e.getClass().getSimpleName()));
    return scheduler;
  }
}
