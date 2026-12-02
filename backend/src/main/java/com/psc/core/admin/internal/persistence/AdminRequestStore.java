package com.psc.core.admin.internal.persistence;

import com.psc.core.shared.persistence.AdminDatabase;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Two-person admin requests (ADR-0034 §5), as {@code psc_admin}. */
@Component
public class AdminRequestStore {

  /** A request row. */
  public record Request(
      UUID id,
      String kind,
      String payload,
      String payloadSha256,
      UUID requestedBy,
      String status,
      UUID decidedBy,
      OffsetDateTime decidedAt,
      String result,
      OffsetDateTime createdAt,
      OffsetDateTime expiresAt,
      boolean expired) {}

  private static final String COLUMNS =
      "SELECT id, kind, payload::text AS payload, payload_sha256, requested_by, status,"
          + " decided_by, decided_at, result::text AS result, created_at, expires_at,"
          + " expires_at <= now() AS expired FROM admin_request";

  private final AdminDatabase db;

  AdminRequestStore(AdminDatabase db) {
    this.db = db;
  }

  /** Runs {@code work} in one admin transaction (lock, act, record). */
  public <T> T inTransaction(Function<Tx, T> work) {
    return db.inTransaction(jdbc -> work.apply(new Tx(jdbc)));
  }

  /** Request operations inside one admin transaction. */
  public static final class Tx {
    private final JdbcClient jdbc;

    Tx(JdbcClient jdbc) {
      this.jdbc = jdbc;
    }

    public Optional<Request> byIdempotencyKey(UUID requestedBy, UUID key) {
      return jdbc.sql(COLUMNS + " WHERE requested_by = :r AND idem_key = :k")
          .param("r", requestedBy)
          .param("k", key)
          .query((rs, n) -> row(rs))
          .optional();
    }

    public Request insert(
        String kind, String payloadJson, String payloadSha256, UUID requestedBy, UUID key) {
      UUID id = UUID.randomUUID();
      jdbc.sql(
              "INSERT INTO admin_request (id, kind, payload, payload_sha256, requested_by,"
                  + " idem_key, expires_at) VALUES (:id, :k, CAST(:p AS jsonb), :h, :r, :key,"
                  + " now())")
          .param("id", id)
          .param("k", kind)
          .param("p", payloadJson)
          .param("h", payloadSha256)
          .param("r", requestedBy)
          .param("key", key)
          .update();
      return lock(id).orElseThrow();
    }

    public Optional<Request> lock(UUID id) {
      return jdbc.sql(COLUMNS + " WHERE id = :id FOR UPDATE")
          .param("id", id)
          .query((rs, n) -> row(rs))
          .optional();
    }

    /** Pending requests of other operators of these kinds, and the caller's own requests. */
    public List<Request> visible(UUID operator, List<String> decidableKinds, int limit) {
      return jdbc.sql(
              COLUMNS
                  + " WHERE requested_by = :o OR (status = 'pending' AND expires_at > now()"
                  + " AND kind = ANY(CAST(:k AS text[])))"
                  + " ORDER BY created_at DESC, id LIMIT :l")
          .param("o", operator)
          .param("k", decidableKinds.toArray(String[]::new))
          .param("l", limit)
          .query((rs, n) -> row(rs))
          .list();
    }

    public void expire(UUID id) {
      jdbc.sql(
              "UPDATE admin_request SET status = 'expired', row_version = row_version + 1"
                  + " WHERE id = :id AND status = 'pending'")
          .param("id", id)
          .update();
    }

    public void decide(
        UUID id, String status, UUID decidedBy, String rationale, String resultJson) {
      jdbc.sql(
              "UPDATE admin_request SET status = :s, decided_by = :d, decided_at = now(),"
                  + " rationale = :r, result = CAST(:res AS jsonb), row_version = row_version + 1"
                  + " WHERE id = :id AND status = 'pending'")
          .param("s", status)
          .param("d", decidedBy)
          .param("r", rationale)
          .param("res", resultJson)
          .param("id", id)
          .update();
    }
  }

  private static Request row(ResultSet rs) throws SQLException {
    return new Request(
        rs.getObject("id", UUID.class),
        rs.getString("kind"),
        rs.getString("payload"),
        rs.getString("payload_sha256"),
        rs.getObject("requested_by", UUID.class),
        rs.getString("status"),
        rs.getObject("decided_by", UUID.class),
        rs.getObject("decided_at", OffsetDateTime.class),
        rs.getString("result"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("expires_at", OffsetDateTime.class),
        rs.getBoolean("expired"));
  }
}
