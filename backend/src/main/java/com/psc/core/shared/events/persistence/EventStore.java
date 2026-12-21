package com.psc.core.shared.events.persistence;

import com.psc.core.shared.events.OutboxRecord;
import com.psc.core.shared.persistence.TenantJdbc;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The outbox relay's and the local queue's database calls (V21). Every statement but {@link
 * #recordConsumed} is a definer function that names identifiers only and takes no tenant from the
 * caller; {@link #recordConsumed} runs in the bound tenant under RLS. Each call needs the caller's
 * transaction.
 */
@Component
public class EventStore {

  private final TenantJdbc jdbc;

  public EventStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Unrelayed events, oldest first, leased; empty when another relay holds the partition. */
  public List<OutboxRecord> claim(int batch, int leaseSeconds) {
    return jdbc.sql("SELECT event_id, tenant_id, event_type FROM relay_outbox_claim(:b, :l)")
        .param("b", batch)
        .param("l", leaseSeconds)
        .query((rs, n) ->
            new OutboxRecord(
                rs.getObject("event_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("event_type")))
        .list();
  }

  /** Copies the named outbox events onto the queue; returns the number of new messages. */
  public int enqueue(String queue, Collection<UUID> eventIds) {
    return jdbc.sql("SELECT enqueue_event_messages(:q, CAST(:ids AS uuid[]))")
        .param("q", queue)
        .param("ids", eventIds.toArray(UUID[]::new))
        .query(Integer.class)
        .single();
  }

  /** Marks the events relayed; returns how many were still unrelayed. */
  public int mark(Collection<UUID> eventIds) {
    return jdbc.sql("SELECT relay_outbox_mark(CAST(:ids AS uuid[]))")
        .param("ids", eventIds.toArray(UUID[]::new))
        .query(Integer.class)
        .single();
  }

  /** Leases due messages of the queue; dead-letters those received 5 times (audited). */
  public List<ReceivedMessage> receive(String queue, int batch, int visibilitySeconds) {
    return jdbc.sql(
            "SELECT message_id, tenant_id, event_type, envelope::text AS envelope, receipt,"
                + " receive_count FROM receive_event_messages(:q, :b, :v)")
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
        .list();
  }

  /** Deletes a message the caller holds; false when its lease was lost. */
  public boolean delete(String queue, ReceivedMessage message) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT delete_event_message(:q, :m, :r)")
            .param("q", queue)
            .param("m", message.messageId())
            .param("r", message.receipt())
            .query(Boolean.class)
            .single());
  }

  /** Makes a held message visible again after the delay; false when its lease was lost. */
  public boolean release(String queue, ReceivedMessage message, int delaySeconds) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT release_event_message(:q, :m, :r, :d)")
            .param("q", queue)
            .param("m", message.messageId())
            .param("r", message.receipt())
            .param("d", delaySeconds)
            .query(Boolean.class)
            .single());
  }

  /** Dead-letters a held message whose envelope does not match its row (audited). */
  public boolean deadLetterInvalid(String queue, ReceivedMessage message) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT dead_letter_event_message(:q, :m, :r, 'invalid_envelope')")
            .param("q", queue)
            .param("m", message.messageId())
            .param("r", message.receipt())
            .query(Boolean.class)
            .single());
  }

  /**
   * Returns held messages that were never handled (behind a failed one in the batch): visible at
   * once, their receive not counted. One call, so one failure cannot strand part of the batch.
   */
  public int returnUnhandled(String queue, List<ReceivedMessage> messages) {
    if (messages.isEmpty()) {
      return 0;
    }
    return jdbc.sql("SELECT return_event_messages(:q, CAST(:m AS uuid[]), CAST(:r AS uuid[]))")
        .param("q", queue)
        .param("m", messages.stream().map(ReceivedMessage::messageId).toArray(UUID[]::new))
        .param("r", messages.stream().map(ReceivedMessage::receipt).toArray(UUID[]::new))
        .query(Integer.class)
        .single();
  }

  /**
   * Records the consumer's use of a message it holds in the bound tenant's ledger (definer: the
   * message must be the tenant's and held with this receipt on the consumer's queue); false when
   * the entry exists already (the effect has committed). Must run in the effect's transaction.
   */
  public boolean recordConsumed(String consumer, ReceivedMessage message) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT record_consumed_event(:c, :e, :r)")
            .param("c", consumer)
            .param("e", message.messageId())
            .param("r", message.receipt())
            .query(Boolean.class)
            .single());
  }
}
