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
      String actor,
      String action,
      String outcome,
      String subjectType,
      String subjectId,
      String correlationId) {}

  /** Null = any. {@code from} is inclusive, {@code to} exclusive. */
  public record Filter(
      UUID actorUserId, String action, String outcome, OffsetDateTime from, OffsetDateTime to) {}

  private final TenantJdbc jdbc;

  AuditQueries(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The addresses are those of people the active tenant knows (RLS). */
  public List<Row> page(Filter filter, Long beforeSeq, int limit) {
    return jdbc.sql(
            "SELECT e.seq, e.occurred_at, e.actor_user_id, u.email, e.action, e.outcome,"
                + " e.subject_type, e.subject_id, e.correlation_id FROM audit_event e"
                + " LEFT JOIN app_user u ON u.id = e.actor_user_id"
                + " WHERE (CAST(:b AS bigint) IS NULL OR e.seq < :b)"
                + " AND (CAST(:u AS uuid) IS NULL OR e.actor_user_id = :u)"
                + " AND (CAST(:a AS text) IS NULL OR e.action = :a)"
                + " AND (CAST(:o AS text) IS NULL OR e.outcome = :o)"
                + " AND (CAST(:f AS timestamptz) IS NULL OR e.occurred_at >= :f)"
                + " AND (CAST(:t AS timestamptz) IS NULL OR e.occurred_at < :t)"
                + " ORDER BY e.seq DESC LIMIT :l")
        .param("u", filter.actorUserId())
        .param("a", filter.action())
        .param("o", filter.outcome())
        .param("f", filter.from())
        .param("t", filter.to())
        .param("b", beforeSeq)
        .param("l", limit + 1)
        .query((rs, n) ->
            new Row(
                rs.getLong("seq"),
                rs.getObject("occurred_at", OffsetDateTime.class),
                rs.getObject("actor_user_id", UUID.class),
                rs.getString("email"),
                rs.getString("action"),
                rs.getString("outcome"),
                rs.getString("subject_type"),
                rs.getString("subject_id"),
                rs.getString("correlation_id")))
        .list();
  }
}
