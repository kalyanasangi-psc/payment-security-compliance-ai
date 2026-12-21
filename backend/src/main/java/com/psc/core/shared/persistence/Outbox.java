package com.psc.core.shared.persistence;

import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.CorrelationId;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional outbox (ADR-0002): domain events are written in the caller's transaction, in the
 * active tenant, as {@code common-event.schema.json} envelopes carrying ids only. {@code
 * shared.events.OutboxRelay} relays them (V21; the local queue until the SQS adapter).
 */
@Component
public class Outbox {

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  public Outbox(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** Appends an event for the active tenant inside the caller's transaction. */
  @Transactional(propagation = Propagation.MANDATORY)
  public UUID append(
      String eventType, String subjectKind, String subjectId, List<String> relatedIds) {
    UUID tenant = TenantContextHolder.require().tenantId();
    UUID eventId = UUID.randomUUID();
    Map<String, Object> envelope = new LinkedHashMap<>();
    envelope.put("schemaVersion", "1.0");
    envelope.put("eventId", eventId.toString());
    envelope.put("eventType", eventType);
    envelope.put("tenantId", tenant.toString());
    envelope.put("occurredAt", TIME.format(Instant.now().truncatedTo(ChronoUnit.MILLIS)));
    envelope.put("source", "psc-core");
    envelope.put("subject", Map.of("kind", subjectKind, "id", subjectId));
    envelope.put("relatedIds", List.copyOf(relatedIds));
    envelope.put("correlationId", CorrelationId.current());
    envelope.put("idempotencyKey", eventId.toString());
    envelope.put("orderingKey", tenant.toString());
    jdbc.sql(
            "INSERT INTO outbox_event (id, tenant_id, event_type, subject_kind, subject_id, envelope)"
                + " VALUES (:id, :t, :e, :k, :s, CAST(:j AS jsonb))")
        .param("id", eventId)
        .param("t", tenant)
        .param("e", eventType)
        .param("k", subjectKind)
        .param("s", subjectId)
        .param("j", json.writeValueAsString(envelope))
        .update();
    return eventId;
  }
}
