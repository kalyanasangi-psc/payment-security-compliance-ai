package com.psc.core.shared.persistence;

import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency-Key handling for creates (tenant- and principal-scoped, RLS-protected table). A
 * replay with the same key and body returns the stored response; a different body is rejected.
 */
@Component
public class Idempotency {

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  public Idempotency(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** Runs {@code action} once per key; the action and the stored key share one transaction. */
  @Transactional
  public ResponseEntity<Object> execute(
      String route, UUID key, Object request, HttpStatus status, Supplier<Object> action) {
    TenantContext context = TenantContextHolder.require();
    UUID principal = context.userId().orElseThrow(ApiException::unauthorized);
    String hash = sha256(json.writeValueAsString(request));
    Optional<Stored> stored =
        jdbc.sql(
                "SELECT request_hash, response_status, response_body::text AS body"
                    + " FROM idempotency_key WHERE tenant_id = :t AND principal_id = :p"
                    + " AND route = :r AND idem_key = :k")
            .param("t", context.tenantId())
            .param("p", principal)
            .param("r", route)
            .param("k", key)
            .query((rs, n) ->
                new Stored(
                    rs.getString("request_hash"),
                    rs.getInt("response_status"),
                    rs.getString("body")))
            .optional();
    if (stored.isPresent()) {
      if (!stored.get().requestHash().equals(hash)) {
        throw new ApiException(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "IDEMPOTENCY_KEY_REUSED",
            "Idempotency-Key was used with a different request");
      }
      JsonNode body = json.readTree(stored.get().body());
      return ResponseEntity.status(stored.get().status()).body(body);
    }
    Object body = action.get();
    try {
      jdbc.sql(
              "INSERT INTO idempotency_key (tenant_id, principal_id, route, idem_key, request_hash,"
                  + " response_status, response_body)"
                  + " VALUES (:t, :p, :r, :k, :h, :s, CAST(:b AS jsonb))")
          .param("t", context.tenantId())
          .param("p", principal)
          .param("r", route)
          .param("k", key)
          .param("h", hash)
          .param("s", status.value())
          .param("b", json.writeValueAsString(body))
          .update();
    } catch (DuplicateKeyException e) {
      // A concurrent request with the same key won; this transaction (and its action) rolls back.
      throw ApiException.conflict(
          "IDEMPOTENCY_KEY_IN_PROGRESS", "A request with this Idempotency-Key is in progress");
    }
    return ResponseEntity.status(status).body(body);
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private record Stored(String requestHash, int status, String body) {}
}
