package com.psc.core.agentrun.internal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A scheduler of its own for {@link AgentRunExpiry}: its best-effort HTTP cancels to the AI service
 * may wait up to the cancel budget plus one request timeout, and must never delay the default
 * scheduler's jobs (security review 1.5d M1). Built directly, so {@code spring.task.scheduling.*}
 * does not apply to it.
 */
@Configuration(value = "agentRunSchedulerConfig", proxyBeanMethods = false)
class AgentRunScheduler {

  static final String NAME = "agentRunScheduler";

  @Bean(NAME)
  ThreadPoolTaskScheduler agentRunScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("agent-run-expiry-");
    return scheduler;
  }
}
