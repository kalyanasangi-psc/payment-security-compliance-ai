package com.psc.core.shared.events.persistence;

import com.psc.core.shared.events.OutboxRecord;
import com.psc.core.shared.persistence.EventsDatabase;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The outbox relay's and the local queue's database calls (V21), as {@code psc_events} on its own
 * pool (V22): each a definer function that names identifiers only and takes no tenant from the
 * caller, each in a short transaction of its own, never inside a tenant transaction.
 */
@Component
public class EventQueueStore {

  private final EventsDatabase db;

  public EventQueueStore(EventsDatabase db) {
    this.db = db;
  }

  /** Unrelayed events, oldest first, each leased; another relay's leased events are skipped. */
  public List<OutboxRecord> claim(int batch, int leaseSeconds) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT event_id, tenant_id, event_type FROM relay_outbox_claim(:b, :l)")
            .param("b", batch)
            .param("l", leaseSeconds)
            .query((rs, n) ->
                new OutboxRecord(
                    rs.getObject("event_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("event_type")))
            .list());
  }

  /** Copies the named leased outbox events onto the queue; returns the number of new messages. */
  public int enqueue(String queue, Collection<UUID> eventIds) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT enqueue_event_messages(:q, CAST(:ids AS uuid[]))")
            .param("q", queue)
            .param("ids", eventIds.toArray(UUID[]::new))
            .query(Integer.class)
            .single());
  }

  /** Marks the leased events relayed; returns how many were. */
  public int mark(Collection<UUID> eventIds) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT relay_outbox_mark(CAST(:ids AS uuid[]))")
            .param("ids", eventIds.toArray(UUID[]::new))
            .query(Integer.class)
            .single());
  }

  /** Leases due messages of the queue; dead-letters those received 5 times (audited). */
  public List<ReceivedMessage> receive(String queue, int batch, int visibilitySeconds) {
    return db.inTransaction(jdbc ->
        jdbc.sql(
                "SELECT message_id, tenant_id, event_type, envelope::text AS envelope,"
                    + " receipt, receive_count FROM receive_event_messages(:q, :b, :v)")
            .param("q", queue)
            .param("b", batch)
            .param("v", visibilitySeconds)
            .query((rs, n) ->
                new ReceivedMessage(
                    rs.getObject("message_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("event_type"),
                    rs.getString("envelope"),
                    rs.getObject("receipt", UUID.class),
                    rs.getInt("receive_count")))
            .list());
  }

  /** Deletes a message the caller holds; false when its lease was lost. */
  public boolean delete(String queue, ReceivedMessage message) {
    return settle("SELECT delete_event_message(:q, :m, :r)", queue, message, null);
  }

  /** Makes a held message visible again after the delay; false when its lease was lost. */
  public boolean release(String queue, ReceivedMessage message, int delaySeconds) {
    return settle("SELECT release_event_message(:q, :m, :r, :d)", queue, message, delaySeconds);
  }

  /** Dead-letters a held message whose envelope does not match its row (audited). */
  public boolean deadLetterInvalid(String queue, ReceivedMessage message) {
    return settle(
        "SELECT dead_letter_event_message(:q, :m, :r, 'invalid_envelope')", queue, message, null);
  }

  /**
   * Returns held messages that were never handled (behind a failed one in the batch): visible at
   * once, their receive not counted. One call, so one failure cannot strand part of the batch.
   */
  public int returnUnhandled(String queue, List<ReceivedMessage> messages) {
    if (messages.isEmpty()) {
      return 0;
    }
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT return_event_messages(:q, CAST(:m AS uuid[]), CAST(:r AS uuid[]))")
            .param("q", queue)
            .param("m", messages.stream().map(ReceivedMessage::messageId).toArray(UUID[]::new))
            .param("r", messages.stream().map(ReceivedMessage::receipt).toArray(UUID[]::new))
            .query(Integer.class)
            .single());
  }

  /** Relayed outbox rows, ledger rows and dead messages older than 90 days (R-OPS). */
  public int purge(int batch) {
    return db.inTransaction(jdbc ->
        jdbc.sql("SELECT purge_event_tables(:b)").param("b", batch).query(Integer.class).single());
  }

  /**
   * The backlog in aggregate (V23): the unrelayed outbox and, per queue, the ready and the dead
   * messages, each as a count and the age of the oldest. No identifiers. Bounded to 5 s
   * (transaction-local) so that a large backlog cannot hold an event-scheduler thread for the
   * pool's full statement limit (review of V23, L2); a timeout leaves the heartbeat stale.
   */
  public List<BacklogRow> backlog() {
    return db.inTransaction(jdbc -> {
      jdbc.sql("SET LOCAL statement_timeout = '5s'").update();
      return jdbc.sql("SELECT kind, queue, items, oldest_age_seconds FROM event_backlog()")
          .query((rs, n) -> {
            double age = rs.getDouble("oldest_age_seconds");
            boolean none = rs.wasNull();
            return new BacklogRow(
                rs.getString("kind"), rs.getString("queue"), rs.getLong("items"), none ? 0 : age);
          })
          .list();
    });
  }

  /**
   * One aggregate of {@link #backlog()}: kind {@code outbox} (queue null), {@code ready} or {@code
   * dead}; the age is 0 when there are no items.
   */
  public record BacklogRow(String kind, String queue, long items, double oldestAgeSeconds) {}

  private boolean settle(String sql, String queue, ReceivedMessage message, Integer delay) {
    return Boolean.TRUE.equals(
        db.inTransaction(jdbc -> {
          var spec =
              jdbc.sql(sql)
                  .param("q", queue)
                  .param("m", message.messageId())
                  .param("r", message.receipt());
          if (delay != null) {
            spec = spec.param("d", delay);
          }
          return spec.query(Boolean.class).single();
        }));
  }
}
