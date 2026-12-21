package com.psc.core.shared.events;

import java.util.Objects;
import java.util.UUID;

/** An outbox event claimed by the relay: identifiers only; the envelope stays in the database. */
public record OutboxRecord(UUID eventId, UUID tenantId, String eventType) {

  public OutboxRecord {
    Objects.requireNonNull(eventId, "eventId");
    Objects.requireNonNull(tenantId, "tenantId");
    Objects.requireNonNull(eventType, "eventType");
  }
}
