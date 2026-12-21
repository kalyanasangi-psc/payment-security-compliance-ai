package com.psc.core.shared.events;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A validated {@code common-event.schema.json} envelope, as a consumer receives it. Its tenant is
 * the tenant of the queued row (checked), and the consumer runs bound to that tenant.
 */
public record EventEnvelope(
    UUID eventId,
    String eventType,
    UUID tenantId,
    Instant occurredAt,
    String subjectKind,
    String subjectId,
    List<String> relatedIds,
    String correlationId) {

  public EventEnvelope {
    Objects.requireNonNull(eventId, "eventId");
    Objects.requireNonNull(eventType, "eventType");
    Objects.requireNonNull(tenantId, "tenantId");
    Objects.requireNonNull(occurredAt, "occurredAt");
    Objects.requireNonNull(subjectKind, "subjectKind");
    Objects.requireNonNull(subjectId, "subjectId");
    relatedIds = List.copyOf(relatedIds);
  }
}
