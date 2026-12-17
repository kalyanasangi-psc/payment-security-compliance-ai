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
    return execute(operator, route, key, request, status, () -> null, verified -> action.get());
  }

  /**
   * As {@link #execute(UUID, String, UUID, Object, HttpStatus, Supplier)}, with a verification step
   * (step-up) that runs after the key is reserved and before the action's transaction, in its own
   * transactions: what it spends (a single-use step-up challenge, the WebAuthn sign counter) and
   * the denials it audits commit even when the action later rolls back (gate 21 review M2). A
   * replay with a stored answer skips it, as before.
   */
  public <V> ResponseEntity<Object> execute(
      UUID operator,
      String route,
      UUID key,
      Object request,
      HttpStatus status,
      Supplier<V> verify,
      java.util.function.Function<V, Object> action) {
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
    Object[] checked = new Object[1];
    boolean passed = false;
    try {
      checked[0] = verify.get();
      passed = true;
    } finally {
      if (!passed) {
        release(reservation);
      }
    }
    @SuppressWarnings("unchecked")
    V verified = (V) checked[0];
    // The action and its stored response commit in one admin transaction (gate 21 fix b): a crash
    // between them used to leave the action committed and the key at status 0, so replays got 409
    // for a day and, after the purge, the same key ran the action again. Admin writes join this
    // transaction (AdminDatabase, PackAdministrationService.action).
    Object[] result = new Object[1];
    ApiException refusal = null;
    boolean settled = false;
    try {
      refusal =
          db.transactionTemplate()
              .execute(tx -> {
                Object body;
                try {
                  body = action.apply(verified);
                } catch (ApiException e) {
                  if (!e.status().is4xxClientError() || tx.isRollbackOnly()) {
                    throw e;
                  }
                  // A refusal keeps what the action recorded about it (denied audit rows, an
                  // expiry) as before, and frees the key in the same commit. Residual (review L3):
                  // a statement that failed inside the action without marking the transaction
                  // rollback-only makes this commit fail; the client then gets 500, not the 4xx.
                  db.inTransaction(jdbc ->
                      jdbc.sql("DELETE FROM admin_idempotency WHERE reservation = :t")
                          .param("t", reservation)
                          .update());
                  return e;
                }
                String response = json.writeValueAsString(body == null ? java.util.Map.of() : body);
                int updated =
                    db.inTransaction(jdbc ->
                        jdbc.sql(
                                "UPDATE admin_idempotency SET response_status = :s, response_body"
                                    + " = CAST(:b AS jsonb) WHERE reservation = :t AND"
                                    + " response_status = 0")
                            .param("t", reservation)
                            .param("s", status.value())
                            .param("b", response)
                            .update());
                if (updated != 1) {
                  // The reservation is gone (purged or released): never commit an unrecorded
                  // action.
                  throw new IllegalStateException("admin idempotency reservation lost");
                }
                result[0] = body;
                return null;
              });
      settled = true;
    } finally {
      if (!settled) {
        release(reservation);
      }
    }
    if (refusal != null) {
      throw refusal;
    }
    return ResponseEntity.status(status).body(result[0]);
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
