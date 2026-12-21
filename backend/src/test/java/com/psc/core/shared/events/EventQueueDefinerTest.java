package com.psc.core.shared.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * The V21 queue definers, called as psc_events (V22), and the ledger definer as psc_app (security
 * review of the outbox relay): psc_app cannot run the relay or queue functions, receipts fence
 * every settle, only events under a relay lease are enqueued or marked, the ledger takes only a
 * message of the caller's tenant that it holds, a tenant that is not active is never received or
 * bound, and returned messages are not counted. Uses its own queue name and cleans up its rows.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventQueueDefinerTest extends IntegrationTest {

  private static final String QUEUE = "test.definers";

  private Fixtures.Tenant tenant;
  private Fixtures.Tenant other;
  private Fixtures.Tenant suspended;
  private final List<UUID> events = new ArrayList<>();

  @BeforeAll
  void tenants() {
    tenant = Fixtures.tenant("Queue definers A");
    other = Fixtures.tenant("Queue definers B");
    suspended = Fixtures.tenant("Queue definers C");
    Fixtures.suspend(suspended);
  }

  @AfterAll
  void cleanUp() {
    for (UUID event : events) {
      Fixtures.exec("DELETE FROM psc.event_message WHERE message_id = ?", event);
      Fixtures.exec("DELETE FROM psc.consumed_event WHERE event_id = ?", event);
      Fixtures.exec("DELETE FROM psc.outbox_event WHERE id = ?", event);
    }
  }

  /** An outbox event written directly (superuser), optionally under a live relay lease. */
  private UUID event(Fixtures.Tenant in, boolean leased) {
    UUID id = UUID.randomUUID();
    Fixtures.exec(
        "INSERT INTO psc.outbox_event (id, tenant_id, event_type, subject_kind, subject_id,"
            + " envelope, relay_claimed_until) VALUES (?, ?, 'assessment.created', 'assessment',"
            + " 'x', jsonb_build_object('schemaVersion', '1.0', 'eventId', ?::text), "
            + (leased ? "now() + interval '1 minute'" : "NULL")
            + ")",
        id,
        in.id(),
        id.toString());
    events.add(id);
    return id;
  }

  private static long scalar(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        s.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        Object v = rs.getObject(1);
        if (v == null) {
          return -1;
        }
        if (v instanceof Boolean b) {
          return b ? 1 : 0;
        }
        return v instanceof Number n ? n.longValue() : 0; // set_config answers text
      }
    }
  }

  private static String array(UUID... ids) {
    List<String> s = new ArrayList<>();
    for (UUID id : ids) {
      s.add(id.toString());
    }
    return "{" + String.join(",", s) + "}";
  }

  /** Receives the queue on the given connection (psc_events); returns (message, receipt) pairs. */
  private static List<UUID[]> receive(Connection app) throws SQLException {
    List<UUID[]> got = new ArrayList<>();
    try (PreparedStatement s =
        app.prepareStatement(
            "SELECT message_id, receipt FROM psc.receive_event_messages(?, 100, 30)")) {
      s.setString(1, QUEUE);
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          got.add(new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)});
        }
      }
    }
    return got;
  }

  private static void visible(UUID event) {
    Fixtures.exec(
        "UPDATE psc.event_message SET visible_at = now() - interval '1 second'"
            + " WHERE queue = ? AND message_id = ?",
        QUEUE,
        event);
  }

  @Test
  void onlyLeasedEventsAreEnqueuedOrMarked() throws Exception {
    UUID unleased = event(tenant, false);
    try (Connection app = Fixtures.asEvents()) {
      assertThat(
              scalar(
                  app, "SELECT psc.enqueue_event_messages(?, ?::uuid[])", QUEUE, array(unleased)))
          .isZero();
      assertThat(scalar(app, "SELECT psc.relay_outbox_mark(?::uuid[])", array(unleased))).isZero();
      UUID leased = event(tenant, true);
      assertThat(
              scalar(app, "SELECT psc.enqueue_event_messages(?, ?::uuid[])", QUEUE, array(leased)))
          .isEqualTo(1);
      assertThat(scalar(app, "SELECT psc.relay_outbox_mark(?::uuid[])", array(leased)))
          .isEqualTo(1);
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.outbox_event WHERE id = ? AND relayed_at IS NULL",
                unleased))
        .isEqualTo(1);
  }

  @Test
  void staleReceiptsSettleNothing() throws Exception {
    UUID e = event(tenant, true);
    try (Connection app = Fixtures.asEvents()) {
      scalar(app, "SELECT psc.enqueue_event_messages(?, ?::uuid[])", QUEUE, array(e));
      UUID first = receive(app).stream().filter(m -> m[0].equals(e)).findFirst().orElseThrow()[1];
      visible(e);
      UUID second = receive(app).stream().filter(m -> m[0].equals(e)).findFirst().orElseThrow()[1];
      assertThat(scalar(app, "SELECT psc.delete_event_message(?, ?, ?)", QUEUE, e, first)).isZero();
      assertThat(scalar(app, "SELECT psc.release_event_message(?, ?, ?, 0)", QUEUE, e, first))
          .isZero();
      assertThat(
              scalar(
                  app,
                  "SELECT psc.dead_letter_event_message(?, ?, ?, 'invalid_envelope')",
                  QUEUE,
                  e,
                  first))
          .isZero();
      assertThat(
              scalar(
                  app,
                  "SELECT psc.return_event_messages(?, ?::uuid[], ?::uuid[])",
                  QUEUE,
                  array(e),
                  array(first)))
          .isZero();
      try (PreparedStatement s =
          app.prepareStatement("SELECT psc.event_message_tenant(?, ?, ?)::text")) {
        s.setString(1, QUEUE);
        s.setObject(2, e);
        s.setObject(3, first);
        try (ResultSet rs = s.executeQuery()) {
          rs.next();
          assertThat(rs.getString(1)).isNull();
        }
        s.setObject(3, second);
        try (ResultSet rs = s.executeQuery()) {
          rs.next();
          assertThat(rs.getString(1)).isEqualTo(tenant.id().toString());
        }
      }
      assertThat(scalar(app, "SELECT psc.delete_event_message(?, ?, ?)", QUEUE, e, second))
          .isEqualTo(1);
    }
  }

  @Test
  void theLedgerTakesOnlyAHeldMessageOfTheCallersTenant() throws Exception {
    UUID e = event(tenant, true);
    UUID receipt;
    try (Connection queue = Fixtures.asEvents()) {
      scalar(queue, "SELECT psc.enqueue_event_messages(?, ?::uuid[])", QUEUE, array(e));
      receipt = receive(queue).stream().filter(m -> m[0].equals(e)).findFirst().orElseThrow()[1];
    }
    try (Connection app = Fixtures.asApp()) {
      app.setAutoCommit(false);
      // Another tenant cannot write the event into its ledger to suppress it (review M1).
      scalar(app, "SELECT set_config('app.tenant_id', ?, true)", other.id().toString());
      assertThatThrownBy(
              () -> scalar(app, "SELECT psc.record_consumed_event(?, ?, ?)", QUEUE, e, receipt))
          .hasMessageContaining("psc:event_not_held");
      app.rollback();
      // Nor the owning tenant without holding the message.
      scalar(app, "SELECT set_config('app.tenant_id', ?, true)", tenant.id().toString());
      assertThatThrownBy(() ->
              scalar(app, "SELECT psc.record_consumed_event(?, ?, ?)", QUEUE, e, UUID.randomUUID()))
          .hasMessageContaining("psc:event_not_held");
      app.rollback();
      scalar(app, "SELECT set_config('app.tenant_id', ?, true)", tenant.id().toString());
      assertThat(scalar(app, "SELECT psc.record_consumed_event(?, ?, ?)", QUEUE, e, receipt))
          .isEqualTo(1);
      assertThat(scalar(app, "SELECT psc.record_consumed_event(?, ?, ?)", QUEUE, e, receipt))
          .isZero();
      app.commit();
      // A direct insert is not allowed at all.
      scalar(app, "SELECT set_config('app.tenant_id', ?, true)", tenant.id().toString());
      assertThatThrownBy(() ->
              app.createStatement()
                  .execute(
                      "INSERT INTO psc.consumed_event (consumer, event_id, tenant_id) VALUES ('"
                          + QUEUE
                          + "', '"
                          + UUID.randomUUID()
                          + "', '"
                          + tenant.id()
                          + "')"))
          .hasMessageContaining("permission denied");
      app.rollback();
    }
  }

  @Test
  void anInactiveTenantsMessagesWaitUncounted() throws Exception {
    UUID e = event(suspended, true);
    try (Connection app = Fixtures.asEvents()) {
      assertThat(scalar(app, "SELECT psc.enqueue_event_messages(?, ?::uuid[])", QUEUE, array(e)))
          .isEqualTo(1);
      assertThat(receive(app)).noneMatch(m -> m[0].equals(e));
    }
    assertThat(
            Fixtures.count(
                "SELECT receive_count FROM psc.event_message WHERE queue = ? AND message_id = ?",
                QUEUE,
                e))
        .isZero();
  }

  @Test
  void returnedMessagesAreNotCounted() throws Exception {
    UUID e = event(tenant, true);
    try (Connection app = Fixtures.asEvents()) {
      scalar(app, "SELECT psc.enqueue_event_messages(?, ?::uuid[])", QUEUE, array(e));
      UUID receipt = receive(app).stream().filter(m -> m[0].equals(e)).findFirst().orElseThrow()[1];
      assertThat(
              scalar(
                  app,
                  "SELECT psc.return_event_messages(?, ?::uuid[], ?::uuid[])",
                  QUEUE,
                  array(e),
                  array(receipt)))
          .isEqualTo(1);
    }
    assertThat(
            Fixtures.count(
                "SELECT receive_count FROM psc.event_message WHERE queue = ? AND message_id = ?"
                    + " AND visible_at <= now() AND receipt IS NULL",
                QUEUE,
                e))
        .isZero();
  }

  @Test
  void theCustomerFacingRoleCannotRunTheRelayOrQueue() throws Exception {
    try (Connection app = Fixtures.asApp()) {
      for (String sql :
          new String[] {
            "SELECT count(*) FROM psc.relay_outbox_claim(10, 30)",
            "SELECT psc.relay_outbox_mark('{}'::uuid[])",
            "SELECT count(*) FROM psc.receive_event_messages('" + QUEUE + "', 10, 30)",
            "SELECT psc.purge_event_tables(10)",
            "SELECT count(*) FROM psc.event_backlog()",
            "SELECT psc.event_message_tenant('" + QUEUE + "', gen_random_uuid(), gen_random_uuid())"
          }) {
        assertThatThrownBy(() -> app.createStatement().executeQuery(sql))
            .as(sql)
            .hasMessageContaining("permission denied");
      }
    }
  }

  private static final String BACKLOG_QUEUE = "test.backlog";

  /** A message written directly (superuser) on the backlog queue; ages are SQL intervals. */
  private void message(Fixtures.Tenant in, String visibleAt, String deadAt) {
    UUID id = UUID.randomUUID();
    events.add(id);
    Fixtures.exec(
        "INSERT INTO psc.event_message (queue, message_id, tenant_id, event_type, envelope,"
            + " visible_at, dead_at, dead_reason) VALUES (?, ?, ?, 'assessment.created', '{}',"
            + " now() + ?::interval, now() + ?::interval,"
            + " CASE WHEN ?::text IS NULL THEN NULL ELSE 'max_receives_exceeded' END)",
        BACKLOG_QUEUE,
        id,
        in.id(),
        visibleAt,
        deadAt,
        deadAt);
  }

  /** event_backlog() as psc_events: kind or kind:queue to {items, oldest age seconds}. */
  private static java.util.Map<String, double[]> backlog() throws SQLException {
    java.util.Map<String, double[]> got = new java.util.HashMap<>();
    try (Connection c = Fixtures.asEvents();
        ResultSet rs =
            c.createStatement()
                .executeQuery(
                    "SELECT kind, queue, items, oldest_age_seconds FROM psc.event_backlog()")) {
      while (rs.next()) {
        String key =
            rs.getString(2) == null ? rs.getString(1) : rs.getString(1) + ":" + rs.getString(2);
        double age = rs.getDouble(4);
        got.put(key, new double[] {rs.getLong(3), rs.wasNull() ? -1 : age});
      }
    }
    return got;
  }

  /**
   * The backlog aggregates (V23): unrelayed outbox age; ready messages of active tenants only, aged
   * from visible_at, without those in backoff; dead messages apart. No row for an empty kind.
   */
  @Test
  void theBacklogCountsWhatWaits() throws Exception {
    assertThat(backlog()).doesNotContainKeys("ready:" + BACKLOG_QUEUE, "dead:" + BACKLOG_QUEUE);
    UUID old = event(tenant, false);
    Fixtures.exec(
        "UPDATE psc.outbox_event SET created_at = now() - interval '30 days' WHERE id = ?", old);
    message(tenant, "-10 minutes", null);
    message(tenant, "-1 minute", null);
    message(tenant, "10 minutes", null); // in backoff or leased: not ready
    message(suspended, "-2 hours", null); // waits for its tenant: not counted
    message(tenant, "-3 hours", "-1 hour");

    java.util.Map<String, double[]> b = backlog();
    assertThat(b.get("outbox")[0]).isGreaterThanOrEqualTo(1);
    assertThat(b.get("outbox")[1]).isGreaterThanOrEqualTo(30 * 86400.0);
    assertThat(b.get("ready:" + BACKLOG_QUEUE)[0]).isEqualTo(2);
    assertThat(b.get("ready:" + BACKLOG_QUEUE)[1]).isBetween(600.0, 3600.0);
    assertThat(b.get("dead:" + BACKLOG_QUEUE)[0]).isEqualTo(1);
    assertThat(b.get("dead:" + BACKLOG_QUEUE)[1]).isBetween(3600.0, 7200.0);
  }

  @org.springframework.beans.factory.annotation.Autowired
  private com.psc.core.shared.persistence.EventsDatabase eventsDatabase;

  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.transaction.PlatformTransactionManager transactions;

  /** Queue work never runs inside another transaction (review of V22, L3). */
  @Test
  void eventsPoolWorkIsRefusedInsideAnOpenTransaction() {
    var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
    assertThatThrownBy(() ->
            tx.executeWithoutResult(status ->
                eventsDatabase.inTransaction(
                    jdbc -> jdbc.sql("SELECT 1").query(Integer.class).single())))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("inside an open transaction");
    Integer one =
        eventsDatabase.inTransaction(jdbc -> jdbc.sql("SELECT 1").query(Integer.class).single());
    assertThat(one).isEqualTo(1);
  }
}
