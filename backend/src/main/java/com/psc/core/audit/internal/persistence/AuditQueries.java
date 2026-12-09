package com.psc.core.audit.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Reads the active tenant's audit events (RLS limits rows to the tenant). */
@Component
public class AuditQueries {

  /** One audit event as returned by the API. */
  public record Row(
      long seq,
      OffsetDateTime occurredAt,
      UUID actorUserId,
      String action,
      String outcome,
      String subjectType,
      String subjectId,
      String correlationId) {}

  private final TenantJdbc jdbc;

  AuditQueries(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public List<Row> page(Long beforeSeq, int limit) {
    return jdbc.sql(
            "SELECT seq, occurred_at, actor_user_id, action, outcome, subject_type, subject_id,"
                + " correlation_id FROM audit_event WHERE (CAST(:b AS bigint) IS NULL OR seq < :b)"
                + " ORDER BY seq DESC LIMIT :l")
        .param("b", beforeSeq)
        .param("l", limit + 1)
        .query((rs, n) ->
            new Row(
                rs.getLong("seq"),
                rs.getObject("occurred_at", OffsetDateTime.class),
                rs.getObject("actor_user_id", UUID.class),
                rs.getString("action"),
                rs.getString("outcome"),
                rs.getString("subject_type"),
                rs.getString("subject_id"),
                rs.getString("correlation_id")))
        .list();
  }
}
