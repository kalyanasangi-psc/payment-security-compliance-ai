package com.psc.core.shared.persistence;

import com.psc.core.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency-Key handling for admin operations (operator-scoped; the tenant-scoped {@code
 * Idempotency} does not apply to operators). A replay with the same key and body returns the stored
 * response; another body is refused.
 */
@Component
public class AdminIdempotency {

  private final AdminDatabase db;
  private final JsonMapper json;

  public AdminIdempotency(AdminDatabase db, JsonMapper json) {
    this.db = db;
    this.json = json;
  }

  /**
   * The key is reserved (status 0) before the action runs, so a concurrent request with the same
   * key gets 409 instead of running twice (review 1.3c L7); a failed action releases it. Rows older
   * than a day are purged for the operator on each call.
   */
  public ResponseEntity<Object> execute(
      UUID operator,
      String route,
      UUID key,
      Object request,
      HttpStatus status,
      Supplier<Object> action) {
    String hash = sha256(json.writeValueAsString(request));
    UUID reservation = UUID.randomUUID();
    Optional<String[]> stored =
        db.inTransaction(jdbc -> {
          jdbc.sql(
                  "DELETE FROM admin_idempotency WHERE operator_id = :o"
                      + " AND created_at < now() - interval '1 day'")
              .param("o", operator)
              .update();
          // Reserve atomically; only the request whose insert succeeded runs the action.
          int reserved =
              jdbc.sql(
                      "INSERT INTO admin_idempotency (operator_id, route, idem_key, request_hash,"
                          + " response_status, response_body, reservation) VALUES (:o, :r, :k,"
                          + " :h, 0, '{}'::jsonb, :t) ON CONFLICT DO NOTHING")
                  .param("o", operator)
                  .param("r", route)
                  .param("k", key)
                  .param("h", hash)
                  .param("t", reservation)
                  .update();
          if (reserved == 1) {
            return Optional.<String[]>empty();
          }
          return jdbc.sql(
                  "SELECT request_hash, response_status::text, response_body::text"
                      + " FROM admin_idempotency WHERE operator_id = :o AND route = :r"
                      + " AND idem_key = :k")
              .param("o", operator)
              .param("r", route)
              .param("k", key)
              .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)})
              .optional()
              // Released meanwhile by a failed attempt: treat as in progress; the client retries.
              .or(() -> Optional.of(new String[] {hash, "0", "{}"}));
        });
    if (stored.isPresent()) {
      if (!stored.get()[0].equals(hash)) {
        throw new ApiException(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "IDEMPOTENCY_KEY_REUSED",
            "Idempotency-Key was used with a different request");
      }
      if ("0".equals(stored.get()[1])) {
        throw ApiException.conflict(
            "IDEMPOTENCY_KEY_IN_PROGRESS", "A request with this Idempotency-Key is in progress");
      }
      return ResponseEntity.status(Integer.parseInt(stored.get()[1]))
          .body(json.readTree(stored.get()[2]));
    }
    Object body = null;
    boolean done = false;
    try {
      body = action.get();
      done = true;
    } finally {
      if (!done) {
        release(reservation);
      }
    }
    String response = json.writeValueAsString(body == null ? java.util.Map.of() : body);
    db.inTransaction(jdbc ->
        jdbc.sql(
                "UPDATE admin_idempotency SET response_status = :s, response_body = CAST(:b AS"
                    + " jsonb) WHERE reservation = :t")
            .param("t", reservation)
            .param("s", status.value())
            .param("b", response)
            .update());
    return ResponseEntity.status(status).body(body);
  }

  /** Releases only this request's own reservation (re-review N-L1). */
  private void release(UUID reservation) {
    db.inTransaction(jdbc ->
        jdbc.sql("DELETE FROM admin_idempotency WHERE reservation = :t AND response_status = 0")
            .param("t", reservation)
            .update());
  }

  static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
