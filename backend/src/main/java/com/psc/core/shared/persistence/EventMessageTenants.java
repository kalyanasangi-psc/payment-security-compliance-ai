package com.psc.core.shared.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The tenant of a queued domain event the caller holds, read through the definer function {@code
 * event_message_tenant} (V21; the only cross-tenant read for event consumers) as {@code psc_events}
 * (V22). Used only by {@code shared.security.SystemContext} (ArchUnit).
 */
@Component
public class EventMessageTenants {

  private final EventsDatabase events;

  public EventMessageTenants(EventsDatabase events) {
    this.events = events;
  }

  /**
   * The message's tenant, or empty when the caller no longer holds it (another receipt, its lease
   * ran out, or it is dead). Runs in its own transaction.
   */
  public Optional<UUID> tenantOf(String queue, UUID messageId, UUID receipt) {
    return Optional.ofNullable(
        events.inTransaction(jdbc ->
            jdbc.sql("SELECT event_message_tenant(:q, :m, :r)")
                .param("q", queue)
                .param("m", messageId)
                .param("r", receipt)
                .query(UUID.class)
                .single()));
  }
}
