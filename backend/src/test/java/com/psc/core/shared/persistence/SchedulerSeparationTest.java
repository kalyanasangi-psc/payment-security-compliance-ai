package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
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
  private static final String LEAD = "leadScheduler";
  private static final String AUDIT_BATCH = "auditBatchScheduler";
  private static final String ROLE_GUARD_SCHEDULER = "roleGuardScheduler";
  private static final String EVENTS = "eventScheduler";

  /** In place of a scheduler, for a job that is on none. */
  private static final String NOT_FOUND = "not found";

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

  /** Assessments Core leads (V50); it waits for the AI service. */
  private static final String AI_LEAD = "com.psc.core.orchestration.internal.Leader.run";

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
          Map.entry(AI_LEAD, LEAD),
          Map.entry(OUTBOX_RELAY, EVENTS),
          Map.entry(EVENT_PURGE, EVENTS),
          Map.entry(EVENT_BACKLOG, EVENTS),
          Map.entry(EMAIL_DELIVERY, EVENTS),
          Map.entry(REMINDERS, EVENTS),
          Map.entry(NOTICE_PURGE, EVENTS),
          Map.entry(INDEX_SWEEP, EVENTS),
          Map.entry(LOOK_AGAIN, EVENTS),
          Map.entry(STATEMENTS, EVENTS));

  /**
   * Other cached contexts have schedulers with the same thread names that run the same jobs. What
   * runs there is no proof for this context, also while the scheduler of that name here is busy.
   */
  @Test
  void aJobOfAnotherContextIsNotTakenForOneOfThisContext() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    ThreadPoolTaskScheduler here = pool();
    ThreadPoolTaskScheduler elsewhere = pool();
    try {
      HeldJob job = new HeldJob(release);
      ScheduledFuture<?> ofElsewhere =
          elsewhere.scheduleWithFixedDelay(job, Instant.now(), Duration.ofHours(1));
      assertThat(job.started.await(10, TimeUnit.SECONDS)).isTrue();
      ScheduledFuture<?> ofHere =
          here.scheduleWithFixedDelay(
              new HeldJob(release), Instant.now().plusSeconds(3600), Duration.ofHours(1));
      block(here, release, "psc-scheduling-");

      Map<String, ThreadPoolTaskScheduler> schedulers = Map.of(DEFAULT, here);
      assertThat(runningOn(ofElsewhere, schedulers)).isEmpty();
      assertThat(runningOn(ofHere, schedulers)).isEmpty();
      assertThat(runningOn(ofElsewhere, Map.of(DEFAULT, elsewhere))).containsExactly(DEFAULT);
    } finally {
      release.countDown();
      here.shutdown();
      elsewhere.shutdown();
    }
  }

  private static ThreadPoolTaskScheduler pool() {
    ThreadPoolTaskScheduler pool = new SchedulingConfig().taskScheduler();
    pool.initialize();
    return pool;
  }

  /** The same job in every context; runs until it is released. */
  private static final class HeldJob implements Runnable {
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release;

    HeldJob(CountDownLatch release) {
      this.release = release;
    }

    @Override
    public void run() {
      started.countDown();
      try {
        release.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Audit batching off: the application's usual test context. */
  @Nested
  class BatchingOff extends IntegrationTest {

    @Autowired ApplicationContext context;

    @Test
    void unnamedJobsRunOnTheDefaultPoolAndAgentRunExpiryOnItsOwn() throws Exception {
      assertThat(context.getBeansOfType(TaskScheduler.class).keySet())
          .containsExactlyInAnyOrder(DEFAULT, AGENT_RUN, LEAD, ROLE_GUARD_SCHEDULER, EVENTS);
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
      // A job held up by a lock stays held up for longer than routing() searches (5 s a job).
      registry.add("psc.db.lock-timeout", () -> "30s");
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
          .containsExactlyInAnyOrder(
              DEFAULT, AGENT_RUN, LEAD, AUDIT_BATCH, ROLE_GUARD_SCHEDULER, EVENTS);
      Map<String, String> expected = new HashMap<>(DEFAULT_JOBS);
      expected.put(AUDIT_BATCH_JOB, AUDIT_BATCH);
      assertThat(routing(context)).isEqualTo(expected);
    }

    /**
     * A job that is running sits in no queue. One that runs for longer than the search (a purge
     * waiting for a lock or a connection) is still found, on the scheduler whose thread runs it.
     */
    @Test
    void aJobThatRunsForLongIsStillFoundOnItsScheduler() throws Exception {
      Map<String, String> expected = new HashMap<>(DEFAULT_JOBS);
      expected.put(AUDIT_BATCH_JOB, AUDIT_BATCH);
      ScheduledFuture<?> purge = future(tasks(context).get(HOUSEKEEPING));
      // A connection of the application's pool, not a new one: late in a full test run the cached
      // contexts can hold every connection the database gives out.
      try (Connection holder = context.getBean(DataSource.class).getConnection();
          Statement s = holder.createStatement()) {
        holder.setAutoCommit(false);
        // Holds up the purge's DELETE until the rollback.
        s.execute("LOCK TABLE psc.oauth_login_request IN SHARE MODE");
        assertThat(staysOutOfTheQueues(purge)).isTrue();

        assertThat(routing(context)).isEqualTo(expected);
        holder.rollback();
      }
    }

    /** True once the job has been in no queue for half a second: it is held up in its run. */
    private boolean staysOutOfTheQueues(ScheduledFuture<?> job) throws InterruptedException {
      Map<String, ThreadPoolTaskScheduler> schedulers =
          context.getBeansOfType(ThreadPoolTaskScheduler.class);
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      int misses = 0;
      while (misses < 25 && System.nanoTime() < deadline) {
        misses = queuedOn(job, schedulers).isEmpty() ? misses + 1 : 0;
        Thread.sleep(20);
      }
      return misses == 25;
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
   * The scheduler bean each job is on at runtime. Between runs its periodic future sits in exactly
   * one scheduler's queue; during a run it is in none, and one of the scheduler's threads runs it.
   * Both places are looked at, so the length of a run does not matter: the repeats only cover the
   * moment a job moves from one to the other. A job in neither place is in the map as {@link
   * #NOT_FOUND}, so that no job is passed over in silence.
   */
  private static Map<String, String> routing(ApplicationContext context)
      throws ReflectiveOperationException, InterruptedException {
    Map<String, ThreadPoolTaskScheduler> schedulers =
        context.getBeansOfType(ThreadPoolTaskScheduler.class);
    Map<String, String> routing = new HashMap<>();
    for (Map.Entry<String, ScheduledTask> task : tasks(context).entrySet()) {
      ScheduledFuture<?> f = future(task.getValue());
      for (int attempt = 0; attempt < 100 && !routing.containsKey(task.getKey()); attempt++) {
        if (f.isDone()) {
          break; // cancelled or ended: a cancelled job can stay in the queue until it is due
        }
        Set<String> found = queuedOn(f, schedulers);
        if (found.isEmpty()) {
          found = runningOn(f, schedulers);
        }
        if (found.size() == 1) {
          routing.put(task.getKey(), found.iterator().next());
        } else {
          Thread.sleep(50);
        }
      }
      routing.putIfAbsent(task.getKey(), NOT_FOUND);
    }
    return routing;
  }

  /** The schedulers with this future in their queue. */
  private static Set<String> queuedOn(
      ScheduledFuture<?> job, Map<String, ThreadPoolTaskScheduler> schedulers) {
    Set<String> found = new TreeSet<>();
    schedulers.forEach((name, scheduler) -> {
      if (scheduler.getScheduledThreadPoolExecutor().getQueue().contains(job)) {
        found.add(name);
      }
    });
    return found;
  }

  /**
   * The scheduler whose own thread runs this very future now. Neither names nor stack traces are
   * compared: another cached test context runs the same jobs on threads of the same names.
   */
  private static Set<String> runningOn(
      ScheduledFuture<?> job, Map<String, ThreadPoolTaskScheduler> schedulers)
      throws ReflectiveOperationException {
    Set<String> found = new TreeSet<>();
    Thread runner = (Thread) internal(FutureTask.class, "runner", job);
    if (runner != null) {
      for (Map.Entry<String, ThreadPoolTaskScheduler> s : schedulers.entrySet()) {
        if (threadsOf(s.getValue().getScheduledThreadPoolExecutor()).contains(runner)) {
          found.add(s.getKey());
        }
      }
    }
    return found;
  }

  private static Set<Thread> threadsOf(ThreadPoolExecutor pool)
      throws ReflectiveOperationException {
    ReentrantLock lock = (ReentrantLock) internal(ThreadPoolExecutor.class, "mainLock", pool);
    lock.lock(); // guards the set of workers
    try {
      Set<Thread> threads = new HashSet<>();
      for (Object worker : (Set<?>) internal(ThreadPoolExecutor.class, "workers", pool)) {
        threads.add((Thread) internal(worker.getClass(), "thread", worker));
      }
      return threads;
    } finally {
      lock.unlock();
    }
  }

  /** A private field of the JDK's pools; the test task in build.gradle.kts opens the package. */
  private static Object internal(Class<?> type, String name, Object of)
      throws ReflectiveOperationException {
    Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(of);
  }
}
