package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Which scheduler each {@code @Scheduled} job runs on, with audit batching off and on (security
 * review 1.5d M1); that a blocked agent-run or audit-batch scheduler, or one busy default thread,
 * does not delay the default scheduler's jobs; and that the pack-admin role guard keeps running
 * with the whole default pool blocked.
 *
 * <p>The routing map is compared exactly: a new or renamed {@code @Scheduled} job fails here until
 * its scheduler is chosen deliberately. Under the {@code test} profile the role guard is scheduled
 * but returns at once (it is not enforced), so this shows its scheduling, not its catalog queries.
 */
class SchedulerSeparationTest {

  private static final String DEFAULT = SchedulingConfig.DEFAULT;
  private static final String AGENT_RUN = "agentRunScheduler";
  private static final String AUDIT_BATCH = "auditBatchScheduler";
  private static final String ROLE_GUARD_SCHEDULER = "roleGuardScheduler";
  private static final String EVENTS = "eventScheduler";

  private static final String HOUSEKEEPING = "com.psc.core.shared.persistence.Housekeeping.purge";
  private static final String REVIEW_EXPIRY = "com.psc.core.review.internal.ReviewExpiry.requeue";
  private static final String UPLOAD_EXPIRY = "com.psc.core.evidence.internal.UploadExpiry.expire";
  private static final String UPLOAD_BACKLOG =
      "com.psc.core.evidence.internal.UploadExpiry.measure";
  private static final String ADMIN_SESSIONS =
      "com.psc.core.identityaccess.internal.persistence.AdminSessionStore.purgeExpired";
  private static final String ROLE_GUARD =
      "com.psc.core.packregistry.internal.persistence.PackAdminRoleGuard.recheck";
  private static final String AGENT_RUN_EXPIRY =
      "com.psc.core.agentrun.internal.AgentRunExpiry.expire";

  /** The outbox relay (V21); the consumers' dispatch is scheduled on the same scheduler in code. */
  private static final String OUTBOX_RELAY = "com.psc.core.shared.events.OutboxRelay.sweep";

  private static final String EVENT_PURGE = "com.psc.core.shared.events.EventHousekeeping.purge";

  /** The event backlog gauges (V23). */
  private static final String EVENT_BACKLOG =
      "com.psc.core.shared.events.EventBacklogMetrics.refresh";

  /** Emails, reminders and deleting old notices (V32): a slow mail server delays no default job. */
  private static final String EMAIL_DELIVERY =
      "com.psc.core.notification.internal.EmailDelivery.deliver";

  private static final String REMINDERS =
      "com.psc.core.notification.internal.NotificationJobs.remind";
  private static final String NOTICE_PURGE =
      "com.psc.core.notification.internal.NotificationJobs.purge";

  /** Evidence that never became searchable (V34). */
  private static final String INDEX_SWEEP = "com.psc.core.retrieval.internal.IndexSweep.sweep";

  private static final String AUDIT_BATCH_JOB =
      "com.psc.core.audit.internal.merkle.AuditBatchJob.run";

  /** Due collections and collectors that disappeared (V35). */
  private static final String COLLECTION_QUEUE =
      "com.psc.core.connections.internal.CollectionQueue.run";

  /** Security tests whose service disappeared (V38). */
  private static final String TEST_JOBS = "com.psc.core.testing.internal.TestJobQueue.run";

  /** The daily look at what needs another look (V39). */
  private static final String LOOK_AGAIN = "com.psc.core.evidence.internal.LookAgainWatch.announce";

  /** Companies with a month to close (V40). */
  private static final String STATEMENTS =
      "com.psc.core.commercial.internal.StatementCloser.announce";

  private static final Map<String, String> DEFAULT_JOBS =
      Map.ofEntries(
          Map.entry(HOUSEKEEPING, DEFAULT),
          Map.entry(REVIEW_EXPIRY, DEFAULT),
          Map.entry(UPLOAD_EXPIRY, DEFAULT),
          Map.entry(UPLOAD_BACKLOG, DEFAULT),
          Map.entry(ADMIN_SESSIONS, DEFAULT),
          Map.entry(COLLECTION_QUEUE, DEFAULT),
          Map.entry(TEST_JOBS, DEFAULT),
          Map.entry(ROLE_GUARD, ROLE_GUARD_SCHEDULER),
          Map.entry(AGENT_RUN_EXPIRY, AGENT_RUN),
          Map.entry(OUTBOX_RELAY, EVENTS),
          Map.entry(EVENT_PURGE, EVENTS),
          Map.entry(EVENT_BACKLOG, EVENTS),
          Map.entry(EMAIL_DELIVERY, EVENTS),
          Map.entry(REMINDERS, EVENTS),
          Map.entry(NOTICE_PURGE, EVENTS),
          Map.entry(INDEX_SWEEP, EVENTS),
          Map.entry(LOOK_AGAIN, EVENTS),
          Map.entry(STATEMENTS, EVENTS));

  /** Audit batching off: the application's usual test context. */
  @Nested
  class BatchingOff extends IntegrationTest {

    @Autowired ApplicationContext context;

    @Test
    void unnamedJobsRunOnTheDefaultPoolAndAgentRunExpiryOnItsOwn() throws Exception {
      assertThat(context.getBeansOfType(TaskScheduler.class).keySet())
          .containsExactlyInAnyOrder(DEFAULT, AGENT_RUN, ROLE_GUARD_SCHEDULER, EVENTS);
      assertThat(routing(context)).isEqualTo(DEFAULT_JOBS);
      assertThat(scheduler(context, DEFAULT).getPoolSize()).isEqualTo(SchedulingConfig.POOL_SIZE);
      // The schedulers (also Executors) leave Boot's application task executor in place.
      assertThat(context.containsBean("applicationTaskExecutor")).isTrue();
      assertThat(
              context
                  .getBean(MeterRegistry.class)
                  .find("psc.security.role_guard.last_success")
                  .gauge())
          .isNotNull();
    }
  }

  /**
   * Audit batching on, with the housekeeping and role-check intervals shortened so progress is
   * visible. The context is closed afterwards so its fast jobs do not run beside other tests.
   */
  @Nested
  @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
  class BatchingOn extends IntegrationTest {

    private static final Duration INTERVAL = Duration.ofMillis(200);
    private static final Path ANCHORS = anchors();

    @Autowired ApplicationContext context;

    @DynamicPropertySource
    static void batching(DynamicPropertyRegistry registry) {
      registry.add("psc.audit.batch.enabled", () -> "true");
      registry.add("psc.audit.db.password", () -> "psc_audit_local_only");
      registry.add("psc.audit.anchor-dir", ANCHORS::toString);
      registry.add("psc.audit.batch.initial-delay", () -> "PT1H");
      registry.add("psc.housekeeping.interval", INTERVAL::toString);
      registry.add("psc.db.role-check-interval", INTERVAL::toString);
    }

    private static Path anchors() {
      try {
        Path dir = Files.createTempDirectory("psc-anchors-scheduling");
        dir.toFile().deleteOnExit(); // stays empty: the batcher's first run is an hour away
        return dir;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Test
    void batchingKeepsItsOwnSchedulerAndUnnamedJobsStayOnTheDefault() throws Exception {
      assertThat(context.getBeansOfType(TaskScheduler.class).keySet())
          .containsExactlyInAnyOrder(DEFAULT, AGENT_RUN, AUDIT_BATCH, ROLE_GUARD_SCHEDULER, EVENTS);
      Map<String, String> expected = new HashMap<>(DEFAULT_JOBS);
      expected.put(AUDIT_BATCH_JOB, AUDIT_BATCH);
      assertThat(routing(context)).isEqualTo(expected);
    }

    @Test
    void blockedSchedulersDoNotDelayTheDefaultJobs() throws Exception {
      CountDownLatch release = new CountDownLatch(1);
      try {
        // Hold the agent-run and audit-batch threads, and one of the two default threads.
        block(scheduler(context, AGENT_RUN), release, "agent-run-expiry-");
        block(scheduler(context, AUDIT_BATCH), release, "audit-batch-");
        block(scheduler(context, DEFAULT), release, "psc-scheduling-");

        Map<String, ScheduledTask> tasks = tasks(context);
        for (String job : DEFAULT_JOBS.keySet()) {
          if (DEFAULT.equals(DEFAULT_JOBS.get(job))) {
            assertThat(ranAgain(tasks.get(job), Duration.ofSeconds(10)))
                .as("%s keeps running while the other schedulers are blocked", job)
                .isTrue();
          }
        }
        // The block was real: agent-run expiry, due every 200 ms, is overdue and has not run.
        assertThat(future(tasks.get(AGENT_RUN_EXPIRY)).getDelay(TimeUnit.MILLISECONDS))
            .isNegative();
      } finally {
        release.countDown();
      }
    }

    @Test
    void roleGuardKeepsRunningWithTheWholeDefaultPoolBlocked() throws Exception {
      CountDownLatch release = new CountDownLatch(1);
      try {
        for (int i = 0; i < SchedulingConfig.POOL_SIZE; i++) {
          block(scheduler(context, DEFAULT), release, "psc-scheduling-");
        }
        Map<String, ScheduledTask> tasks = tasks(context);
        assertThat(ranAgain(tasks.get(ROLE_GUARD), Duration.ofSeconds(10))).isTrue();
        // The block was real: housekeeping, due every 200 ms, is overdue and has not run.
        Thread.sleep(INTERVAL.multipliedBy(2).toMillis());
        assertThat(future(tasks.get(HOUSEKEEPING)).getDelay(TimeUnit.MILLISECONDS)).isNegative();
      } finally {
        release.countDown();
      }
    }
  }

  /** Occupies one thread of the scheduler until released; returns once it is running. */
  private static void block(
      ThreadPoolTaskScheduler scheduler, CountDownLatch release, String prefix)
      throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    String[] thread = new String[1];
    scheduler.execute(() -> {
      thread[0] = Thread.currentThread().getName();
      started.countDown();
      try {
        release.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    assertThat(started.await(10, TimeUnit.SECONDS)).as("blocker on %s started", prefix).isTrue();
    assertThat(thread[0]).startsWith(prefix);
  }

  /**
   * True once a fixed-delay task has run again: its next execution moves on by at least half an
   * interval. Spring derives it from the future's delay (so it jitters by a few milliseconds) and
   * gives none while the task is due or running.
   */
  private static boolean ranAgain(ScheduledTask task, Duration timeout)
      throws InterruptedException {
    Instant first = null;
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      Instant next = task.nextExecution();
      if (first == null) {
        first = next;
      } else if (next != null && Duration.between(first, next).toMillis() >= 100) {
        return true;
      }
      Thread.sleep(20);
    }
    return false;
  }

  /** The task's periodic future (package-private in Spring; read for this check only). */
  private static ScheduledFuture<?> future(ScheduledTask task) throws ReflectiveOperationException {
    Field future;
    try {
      future = ScheduledTask.class.getDeclaredField("future");
    } catch (NoSuchFieldException e) {
      throw new AssertionError(
          "Spring's ScheduledTask no longer has a 'future' field; update this test's routing check",
          e);
    }
    future.setAccessible(true);
    return (ScheduledFuture<?>) future.get(task);
  }

  private static ThreadPoolTaskScheduler scheduler(ApplicationContext context, String name) {
    return context.getBean(name, ThreadPoolTaskScheduler.class);
  }

  private static Map<String, ScheduledTask> tasks(ApplicationContext context) {
    Map<String, ScheduledTask> tasks = new HashMap<>();
    for (ScheduledTask task :
        context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks()) {
      tasks.put(task.toString(), task);
    }
    return tasks;
  }

  /**
   * The scheduler bean each job is queued on at runtime: its periodic future sits in exactly one
   * scheduler's queue between runs (retried while a run is in progress).
   */
  private static Map<String, String> routing(ApplicationContext context)
      throws ReflectiveOperationException, InterruptedException {
    Map<String, ThreadPoolTaskScheduler> schedulers =
        context.getBeansOfType(ThreadPoolTaskScheduler.class);
    Map<String, String> routing = new HashMap<>();
    for (Map.Entry<String, ScheduledTask> task : tasks(context).entrySet()) {
      ScheduledFuture<?> f = future(task.getValue());
      for (int attempt = 0; attempt < 100 && !routing.containsKey(task.getKey()); attempt++) {
        for (Map.Entry<String, ThreadPoolTaskScheduler> s : schedulers.entrySet()) {
          if (s.getValue().getScheduledThreadPoolExecutor().getQueue().contains(f)) {
            routing.put(task.getKey(), s.getKey());
          }
        }
        if (!routing.containsKey(task.getKey())) {
          Thread.sleep(50);
        }
      }
    }
    return routing;
  }
}
