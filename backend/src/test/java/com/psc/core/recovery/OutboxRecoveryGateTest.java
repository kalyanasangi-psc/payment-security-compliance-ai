package com.psc.core.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.psc.core.shared.events.EventDispatcher;
import com.psc.core.shared.events.OutboxRecord;
import com.psc.core.shared.events.OutboxRelay;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Passkey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Release gate 21, domain events (NFR-AVL-06/07; ADR-0002 local implementation, V21): outbox events
 * are relayed to the local queue and consumed at least once by an idempotent consumer. Each case
 * injects a fault in the relay or the consumer and counts the consumer's effects per event (one
 * success audit row in the event's tenant): a case passes when every event has exactly one effect
 * (none lost, none duplicated), or, for a consumer that always fails or an envelope that does not
 * match its row, none and a dead-lettered message kept with its reason (parked, not lost).
 *
 * <p>The relay and the dispatch run explicitly (the test profile turns their schedules off). The
 * recording consumer ({@link RecordingEventConsumer}, in every test context and inert there)
 * subscribes to every event type, so the events every earlier test wrote are relayed and consumed
 * too (case O7). Synthetic data only. Report: {@code build/workflow-recovery-outbox-report.json}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxRecoveryGateTest extends IntegrationTest {

  static final Path REPORT = Path.of("build/workflow-recovery-outbox-report.json");
  static final String CONSUMER = RecordingEventConsumer.NAME;
  static final String EFFECT = RecordingEventConsumer.EFFECT;

  @Value("${local.server.port}")
  private int port;

  @Autowired private OutboxRelay relay;
  @Autowired private EventDispatcher dispatcher;
  @Autowired private Outbox outbox;
  @Autowired private PlatformTransactionManager transactions;

  private final List<Map<String, Object>> results = new ArrayList<>();
  private Fixtures.Tenant tenant;
  private Fixtures.Tenant other;
  private long backlog;

  @BeforeAll
  void drainBacklog() throws Exception {
    tenant = Fixtures.tenant("Outbox gate A");
    other = Fixtures.tenant("Outbox gate B");
    backlog = Fixtures.count("SELECT count(*) FROM psc.outbox_event WHERE relayed_at IS NULL");
    relayAll();
    drain();
  }

  @AfterAll
  void report() throws Exception {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("gate", 21);
    report.put("suite", "workflow-recovery-outbox");
    report.put("generatedAt", Instant.now().toString());
    report.put("cases", results.size());
    report.put("lost", results.stream().mapToInt(r -> (int) r.get("lost")).sum());
    report.put("duplicates", results.stream().mapToInt(r -> (int) r.get("duplicates")).sum());
    report.put("results", results);
    report.put(
        "limitations",
        List.of(
            "Local PostgreSQL queue only (ADR-0002 local implementation); SQS redelivery, FIFO"
                + " groups and DLQ alarms come with the AWS increment",
            "Crashes are simulated in-process (a publish without its mark, a failure after the"
                + " consumer's commit); no process or pod is killed",
            "Time passing (relay leases, visibility and backoff) is simulated by the superuser"
                + " moving the timestamps",
            "The consumer is a test consumer; Core has no production consumer yet"));
    report.put(
        "passed",
        !results.isEmpty() && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("passed"))));
    Files.createDirectories(REPORT.getParent());
    Files.writeString(
        REPORT, Passkey.json().writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }

  // ---------- Cases ----------

  @Test
  void o1RelayStopsAfterPublishingBeforeMarking() throws Exception {
    List<UUID> events = append(tenant, 5);
    List<OutboxRecord> claimed = relay.claim();
    assertThat(claimed)
        .extracting(OutboxRecord::eventId)
        .containsExactlyInAnyOrderElementsOf(events);
    assertThat(relay.publish(claimed)).hasSize(5); // published; the relay stops before the mark
    drain();
    expireRelayLeases(events);
    relayAll(); // published again, then marked
    drain();
    record("O1", "relay stops after publishing, before marking", events, 1, true);
  }

  @Test
  void o2ConsumerCrashesAfterCommittingBeforeDeleting() throws Exception {
    List<UUID> events = append(tenant, 3);
    RecordingEventConsumer.CRASH_AFTER_COMMIT.add(events.get(1));
    relayAll();
    Throwable crash = catchThrowable(() -> dispatcher.dispatchOnce(CONSUMER));
    makeVisible();
    drain();
    long ledger =
        Fixtures.count(
            "SELECT count(*) FROM psc.consumed_event WHERE consumer = ? AND event_id = ?",
            CONSUMER,
            events.get(1));
    record(
        "O2",
        "consumer commits its effect, then crashes before deleting the message",
        events,
        1,
        crash != null && ledger == 1);
  }

  @Test
  void o3TwoRelaysRunConcurrently() throws Exception {
    List<UUID> events = append(tenant, 150);
    Set<UUID> first = ConcurrentHashMap.newKeySet();
    Set<UUID> second = ConcurrentHashMap.newKeySet();
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger overlaps = new AtomicInteger();
    Thread a = new Thread(() -> relayInto(start, first), "relay-a");
    Thread b = new Thread(() -> relayInto(start, second), "relay-b");
    a.start();
    b.start();
    start.countDown();
    a.join(60_000);
    b.join(60_000);
    for (UUID id : first) {
      if (second.contains(id)) {
        overlaps.incrementAndGet();
      }
    }
    relayAll();
    long messages =
        Fixtures.count(
            "SELECT count(*) FROM psc.event_message WHERE queue = ? AND message_id = ANY (?::uuid[])",
            CONSUMER,
            array(events));
    drain();
    record(
        "O3",
        "two relays claim and publish concurrently",
        events,
        1,
        overlaps.get() == 0 && messages <= events.size());
  }

  @Test
  void o4ConsumerFailsTwiceThenSucceeds() throws Exception {
    List<UUID> events = append(tenant, 1);
    RecordingEventConsumer.FAIL_TIMES.put(events.get(0), 2);
    relayAll();
    int failures = 0;
    for (int i = 0; i < 2; i++) {
      if (catchThrowable(() -> dispatcher.dispatchOnce(CONSUMER)) != null) {
        failures++;
      }
      makeVisible();
    }
    drain();
    long remaining = messages(events);
    record("O4", "consumer fails twice, then succeeds", events, 1, failures == 2 && remaining == 0);
  }

  @Test
  void o5ConsumerAlwaysFails() throws Exception {
    List<UUID> events = append(tenant, 1);
    RecordingEventConsumer.FAIL_TIMES.put(events.get(0), 1000);
    relayAll();
    for (int i = 0; i < 6; i++) {
      catchThrowable(() -> dispatcher.dispatchOnce(CONSUMER));
      makeVisible();
    }
    RecordingEventConsumer.FAIL_TIMES.remove(events.get(0));
    String dead =
        Fixtures.text(
            "SELECT dead_reason FROM psc.event_message WHERE queue = ? AND message_id = ?",
            CONSUMER,
            events.get(0));
    long audited =
        Fixtures.count(
            "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND subject_id = ?"
                + " AND action = 'eventDeadLettered' AND outcome = 'failure'",
            tenant.id(),
            events.get(0).toString());
    record(
        "O5",
        "consumer always fails: dead-lettered after 5 receives",
        events,
        0,
        "max_receives_exceeded".equals(dead) && audited == 1);
  }

  @Test
  void o6EnvelopeTamperedToAnotherTenant() throws Exception {
    List<UUID> events = append(tenant, 1);
    relayAll();
    Fixtures.exec(
        "UPDATE psc.event_message SET envelope = jsonb_set(envelope, '{tenantId}', to_jsonb(?::text))"
            + " WHERE queue = ? AND message_id = ?",
        other.id().toString(),
        CONSUMER,
        events.get(0));
    drain();
    String dead =
        Fixtures.text(
            "SELECT dead_reason FROM psc.event_message WHERE queue = ? AND message_id = ?",
            CONSUMER,
            events.get(0));
    long inOther =
        Fixtures.count(
            "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND subject_id = ?",
            other.id(),
            events.get(0).toString());
    long ledger =
        Fixtures.count("SELECT count(*) FROM psc.consumed_event WHERE event_id = ?", events.get(0));
    record(
        "O6",
        "envelope tampered to name another tenant",
        events,
        0,
        "invalid_envelope".equals(dead) && inOther == 0 && ledger == 0);
  }

  @Test
  void o7RealEventsFromRealFlowsAndTheSuiteBacklog() throws Exception {
    AssessmentWorld world = world();
    String assessment = world.createAssessment(world.manager);
    WorkflowRecoveryGateTest.toScoping(world, assessment);
    List<UUID> events =
        Fixtures.uuids(
            "SELECT id FROM psc.outbox_event WHERE tenant_id = ? ORDER BY created_at",
            world.tenant.id());
    relayAll();
    drain();
    long unrelayed =
        Fixtures.count("SELECT count(*) FROM psc.outbox_event WHERE relayed_at IS NULL");
    // Every relayed event an earlier test wrote was consumed once, in its own tenant; events of a
    // tenant that is not active wait on the queue, uncounted (parked, not lost).
    long parked =
        Fixtures.count(
            "SELECT count(*) FROM psc.event_message m JOIN psc.tenant t ON t.id = m.tenant_id"
                + " AND t.status <> 'active' WHERE m.queue = ? AND m.dead_at IS NULL",
            CONSUMER);
    long backlogMissing =
        Fixtures.count(
            "SELECT count(*) FROM psc.outbox_event o JOIN psc.tenant t ON t.id = o.tenant_id"
                + " AND t.status = 'active' WHERE o.relayed_at IS NOT NULL"
                + " AND NOT EXISTS (SELECT 1 FROM psc.consumed_event c WHERE c.consumer = ?"
                + " AND c.event_id = o.id AND c.tenant_id = o.tenant_id)"
                + " AND NOT EXISTS (SELECT 1 FROM psc.event_message m WHERE m.queue = ?"
                + " AND m.message_id = o.id AND m.dead_at IS NOT NULL)",
            CONSUMER,
            CONSUMER);
    record(
        "O7",
        "real events (assessment, lifecycle, review) and the suite's backlog",
        events,
        1,
        !events.isEmpty() && unrelayed == 0 && backlogMissing == 0,
        Map.of(
            "backlogAtStart", backlog,
            "unrelayedAfter", unrelayed,
            "backlogNotConsumed", backlogMissing,
            "parkedInactiveTenants", parked));
  }

  @Test
  void o8APoisonMessageDoesNotDeadLetterTheOnesBehindIt() throws Exception {
    List<UUID> poison = append(tenant, 1);
    RecordingEventConsumer.FAIL_TIMES.put(poison.get(0), 1000);
    relayAll();
    List<UUID> healthy = append(tenant, 3);
    relayAll();
    // The poison message is first in every batch: the handler fails, the rest is returned
    // uncounted.
    // Backoff keeps it out of later batches, so it is moved first again before each dispatch.
    for (int i = 0; i < 6; i++) {
      Fixtures.exec(
          "UPDATE psc.event_message SET visible_at = now() - interval '1 hour'"
              + " WHERE queue = ? AND message_id = ? AND dead_at IS NULL",
          CONSUMER,
          poison.get(0));
      Fixtures.exec(
          "UPDATE psc.event_message SET visible_at = now() - interval '1 minute'"
              + " WHERE queue = ? AND message_id = ANY (?::uuid[])",
          CONSUMER,
          array(healthy));
      catchThrowable(() -> dispatcher.dispatchOnce(CONSUMER));
      if (messages(healthy) == 0) {
        break;
      }
    }
    RecordingEventConsumer.FAIL_TIMES.remove(poison.get(0));
    drain();
    long healthyDead =
        Fixtures.count(
            "SELECT count(*) FROM psc.event_message WHERE queue = ? AND dead_at IS NOT NULL"
                + " AND message_id = ANY (?::uuid[])",
            CONSUMER,
            array(healthy));
    record(
        "O8",
        "a poison message first in the batch; healthy messages behind it",
        healthy,
        1,
        healthyDead == 0);
  }

  // ---------- Helpers ----------

  /**
   * The assessment world for O7. Its pack set-up once failed intermittently in full-suite runs
   * (PSQLException in syncSourceRegister, with no server-side error: the database's connection
   * slots, while this class had a Spring context of its own). When it fails, the database's recent
   * errors are put in the failure's message, so the cause is in the test report.
   */
  private AssessmentWorld world() {
    java.util.concurrent.atomic.AtomicReference<AssessmentWorld> made =
        new java.util.concurrent.atomic.AtomicReference<>();
    Throwable failure =
        catchThrowable(() ->
            made.set(
                new AssessmentWorld(
                    port, Files.createTempDirectory("psc-gate21-outbox"), "sds-1")));
    if (failure != null) {
      List<String> errors =
          com.psc.core.support.Containers.POSTGRES
              .getLogs()
              .lines()
              .filter(l -> l.matches(".*\\b(ERROR|FATAL|DETAIL):.*"))
              .toList();
      throw new AssertionError(
          "O7 assessment set-up failed; recent database errors:\n"
              + String.join("\n", errors.subList(Math.max(0, errors.size() - 30), errors.size())),
          failure);
    }
    return made.get();
  }

  private void relayInto(CountDownLatch start, Set<UUID> claimedHere) {
    try {
      start.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    for (int i = 0; i < 20; i++) {
      List<OutboxRecord> claimed = relay.claim();
      claimed.forEach(c -> claimedHere.add(c.eventId()));
      if (!claimed.isEmpty()) {
        relay.publishAndMark(claimed);
      }
    }
  }

  /** Appends {@code n} synthetic events in the tenant, one transaction, ids in claim order. */
  private List<UUID> append(Fixtures.Tenant in, int n) {
    TransactionTemplate tx = new TransactionTemplate(transactions);
    List<UUID> ids =
        TenantContextHolder.callInTenant(
            in.id(),
            () ->
                tx.execute(status -> {
                  List<UUID> made = new ArrayList<>();
                  for (int i = 0; i < n; i++) {
                    made.add(
                        outbox.append(
                            "assessment.created",
                            "assessment",
                            UUID.randomUUID().toString(),
                            List.of()));
                  }
                  return made;
                }));
    return List.copyOf(ids);
  }

  private void relayAll() {
    for (int i = 0; i < 10_000 && relay.relayOnce() > 0; i++) {
      // until nothing is left to claim
    }
  }

  /** Dispatches until the queue has no due message; handler failures do not stop it. */
  private void drain() {
    for (int i = 0; i < 100_000; i++) {
      AtomicInteger got = new AtomicInteger();
      catchThrowable(() -> got.set(dispatcher.dispatchOnce(CONSUMER)));
      if (got.get() == 0
          && Fixtures.count(
                  "SELECT count(*) FROM psc.event_message m JOIN psc.tenant t ON t.id = m.tenant_id"
                      + " AND t.status = 'active' WHERE m.queue = ? AND m.dead_at IS NULL"
                      + " AND m.visible_at <= now()",
                  CONSUMER)
              == 0) {
        return;
      }
    }
  }

  /** Time passes: every waiting message of the queue is due again. */
  private static void makeVisible() {
    Fixtures.exec(
        "UPDATE psc.event_message SET visible_at = now() - interval '1 second'"
            + " WHERE queue = ? AND dead_at IS NULL",
        CONSUMER);
  }

  /** Time passes: the relay's leases on these events have run out. */
  private static void expireRelayLeases(List<UUID> events) {
    Fixtures.exec(
        "UPDATE psc.outbox_event SET relay_claimed_until = now() - interval '1 second'"
            + " WHERE id = ANY (?::uuid[]) AND relayed_at IS NULL",
        array(events));
  }

  private static long messages(List<UUID> events) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.event_message WHERE queue = ? AND message_id = ANY (?::uuid[])",
        CONSUMER,
        array(events));
  }

  private static String array(List<UUID> ids) {
    return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
  }

  /**
   * Counts each event's effects in its own tenant and records the case: {@code lost} counts events
   * below the expected effects (a dead-lettered message kept with its reason is parked, not lost),
   * {@code duplicates} those above it or applied in another tenant.
   */
  private void record(String id, String fault, List<UUID> events, int expected, boolean behaved) {
    record(id, fault, events, expected, behaved, Map.of());
  }

  private void record(
      String id,
      String fault,
      List<UUID> events,
      int expected,
      boolean behaved,
      Map<String, Object> details) {
    int lost = 0;
    int duplicates = 0;
    Set<UUID> notRelayed = new HashSet<>();
    for (UUID event : events) {
      UUID eventTenant =
          Fixtures.uuid("SELECT tenant_id FROM psc.outbox_event WHERE id = ?", event);
      long own =
          Fixtures.count(
              "SELECT count(*) FROM psc.audit_event WHERE action = ? AND subject_id = ?"
                  + " AND tenant_id = ?",
              EFFECT,
              event.toString(),
              eventTenant);
      long elsewhere =
          Fixtures.count(
              "SELECT count(*) FROM psc.audit_event WHERE action = ? AND subject_id = ?"
                  + " AND tenant_id <> ?",
              EFFECT,
              event.toString(),
              eventTenant);
      if (own < expected) {
        lost++;
      }
      if (own > expected || elsewhere > 0) {
        duplicates++;
      }
      if (Fixtures.count(
              "SELECT count(*) FROM psc.outbox_event WHERE id = ? AND relayed_at IS NULL", event)
          > 0) {
        notRelayed.add(event);
      }
    }
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("id", id);
    r.put("group", "domain_events");
    r.put("fault", fault);
    r.put("events", events.size());
    r.put("expectedEffectsPerEvent", expected);
    r.put("lost", lost);
    r.put("duplicates", duplicates);
    r.put("notRelayed", notRelayed.size());
    r.putAll(details);
    r.put("passed", lost == 0 && duplicates == 0 && notRelayed.isEmpty() && behaved);
    results.add(r);
    assertThat(r.get("passed")).as("%s", r).isEqualTo(true);
  }
}
