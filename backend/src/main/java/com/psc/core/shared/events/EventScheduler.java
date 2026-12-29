package com.psc.core.shared.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A scheduler of its own for the outbox relay and the event dispatcher, so that a slow consumer or
 * transport never delays the default scheduler's jobs (as {@code AgentRunScheduler}). Two threads:
 * relaying and consuming do not wait for each other.
 */
@Configuration(value = "eventSchedulerConfig", proxyBeanMethods = false)
public class EventScheduler {

  private static final Logger LOG = LoggerFactory.getLogger(EventScheduler.class);

  public static final String NAME = "eventScheduler";

  @Bean(NAME)
  ThreadPoolTaskScheduler eventScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(2);
    scheduler.setThreadNamePrefix("domain-events-");
    // A failed run is retried by the next one; consumer and transport exceptions may carry data,
    // so only their class is logged.
    scheduler.setErrorHandler(failure ->
        LOG.warn("Domain-event job failed ({}); retried", failure.getClass().getSimpleName()));
    return scheduler;
  }
}
