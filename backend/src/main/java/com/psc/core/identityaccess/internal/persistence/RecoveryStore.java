package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Step-up recovery requests of the active tenant (ADR-0032 §8). */
@Component
public class RecoveryStore {

  /** A recovery request. */
  public record Request(
      UUID id, UUID userId, String status, OffsetDateTime requestedAt, OffsetDateTime eligibleAt) {}

  private static final String COLUMNS = "id, user_id, status, requested_at, eligible_at";

  private final TenantJdbc jdbc;

  RecoveryStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Request> open(UUID userId) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM stepup_recovery_request WHERE user_id = :u"
                + " AND status IN ('pending', 'approved')")
        .param("u", userId)
        .query((rs, n) -> row(rs))
        .optional();
  }

  public Optional<Request> byId(UUID id) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM stepup_recovery_request WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> row(rs))
        .optional();
  }

  public List<Request> list() {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM stepup_recovery_request ORDER BY requested_at DESC LIMIT 200")
        .query((rs, n) -> row(rs))
        .list();
  }

  public Request insert(UUID userId, String reason) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO stepup_recovery_request (id, tenant_id, user_id, reason)"
                + " VALUES (:id, :t, :u, :r)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("u", userId)
        .param("r", reason)
        .update();
    return byId(id).orElseThrow();
  }

  public boolean reject(UUID id, UUID admin, String method, String reference) {
    return jdbc.sql(
                "UPDATE stepup_recovery_request SET status = 'rejected', decided_by = :a,"
                    + " decided_at = now(), oob_method = :m, oob_reference = :r"
                    + " WHERE id = :id AND status = 'pending' AND user_id <> :a")
            .param("a", admin)
            .param("m", method)
            .param("r", reference)
            .param("id", id)
            .update()
        > 0;
  }

  /** Approves through the definer function; returns the requester, or empty if not allowed. */
  public Optional<UUID> approve(UUID id, String method, String reference) {
    return Optional.ofNullable(
        jdbc.sql("SELECT approve_step_up_recovery(:id, :m, :r)")
            .param("id", id)
            .param("m", method)
            .param("r", reference)
            .query(UUID.class)
            .single());
  }

  public boolean complete(UUID id) {
    return jdbc.sql(
                "UPDATE stepup_recovery_request SET status = 'completed', completed_at = now()"
                    + " WHERE id = :id AND status = 'approved' AND eligible_at <= now()")
            .param("id", id)
            .update()
        > 0;
  }

  private static Request row(java.sql.ResultSet rs) throws java.sql.SQLException {
    return new Request(
        rs.getObject("id", UUID.class),
        rs.getObject("user_id", UUID.class),
        rs.getString("status"),
        rs.getObject("requested_at", OffsetDateTime.class),
        rs.getObject("eligible_at", OffsetDateTime.class));
  }
}
