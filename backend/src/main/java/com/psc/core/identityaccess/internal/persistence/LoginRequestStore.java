package com.psc.core.identityaccess.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Pending OIDC login requests (platform table, single use, short-lived). */
@Component
public class LoginRequestStore {

  private final TenantJdbc jdbc;

  LoginRequestStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(
      String listener, String stateHash, String bindingHash, byte[] payload, Instant expiresAt) {
    jdbc.sql(
            "INSERT INTO oauth_login_request (state_hash, binding_hash, payload, expires_at,"
                + " listener) VALUES (:s, :b, :p, :e, :l)")
        .param("l", listener)
        .param("s", stateHash)
        .param("b", bindingHash)
        .param("p", payload)
        .param("e", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
        .update();
  }

  /** Pending (unexpired) requests of one listener, counted up to {@code cap}. */
  public int pending(String listener, int cap) {
    return jdbc.sql(
            "SELECT count(*) FROM (SELECT 1 FROM oauth_login_request WHERE expires_at > now()"
                + " AND listener = :l LIMIT :c) pending")
        .param("l", listener)
        .param("c", cap)
        .query(Integer.class)
        .single();
  }

  /** Atomically consumes the request when state, browser binding and expiry all match. */
  public Optional<byte[]> take(String listener, String stateHash, String bindingHash) {
    return jdbc.sql(
            "DELETE FROM oauth_login_request WHERE state_hash = :s AND binding_hash = :b"
                + " AND listener = :l AND expires_at > now() RETURNING payload")
        .param("l", listener)
        .param("s", stateHash)
        .param("b", bindingHash)
        .query(byte[].class)
        .optional();
  }

  public Optional<byte[]> peek(String listener, String stateHash, String bindingHash) {
    return jdbc.sql(
            "SELECT payload FROM oauth_login_request WHERE state_hash = :s AND binding_hash = :b"
                + " AND listener = :l AND expires_at > now()")
        .param("l", listener)
        .param("s", stateHash)
        .param("b", bindingHash)
        .query(byte[].class)
        .optional();
  }
}
