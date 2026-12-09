package com.psc.core.identityaccess;

import java.time.Instant;
import java.util.Objects;

/**
 * A minted on-behalf-of token (ADR-0018 rev 3, ADR-0028 §3): a compact JWS for the internal tool
 * listener. Never persisted, never logged: {@link #toString()} is redacted, and only the run
 * protocol hands {@link #value()} to the AI runtime.
 */
public final class OboToken {

  private final String value;
  private final String jti;
  private final Instant expiresAt;

  public OboToken(String value, String jti, Instant expiresAt) {
    this.value = Objects.requireNonNull(value, "value");
    this.jti = Objects.requireNonNull(jti, "jti");
    this.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
  }

  /** The compact serialisation; hand it only to the AI runtime, never to logs or storage. */
  public String value() {
    return value;
  }

  /** Token id (not secret), for audit details. */
  public String jti() {
    return jti;
  }

  public Instant expiresAt() {
    return expiresAt;
  }

  @Override
  public String toString() {
    return "OboToken[jti=" + jti + ", value=redacted]";
  }
}
