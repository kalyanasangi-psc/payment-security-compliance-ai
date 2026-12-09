package com.psc.core.identityaccess.internal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/**
 * The authentication in an admin session (ADR-0034 §2–3): operator id, roles granted by workforce
 * IdP groups at sign-in, the identifiers used for segregation of duties, and sign-in times. No IdP
 * tokens or claims are kept.
 */
public final class OperatorAuthentication extends AbstractAuthenticationToken {

  private static final long serialVersionUID = 1L;

  private final UUID operatorId;
  // String arrays, not collections: deserializing HashSet or ArrayList needs Map.Entry[] or
  // Object[], which the session allowlist refuses (SessionSerialization allows only String[]).
  private final String[] roles;
  private final String[] identities;
  private final Instant authenticatedAt;
  private final Instant idpAuthenticatedAt;

  OperatorAuthentication(
      UUID operatorId,
      Set<String> roles,
      Set<String> identities,
      Instant authenticatedAt,
      Instant idpAuthenticatedAt) {
    super(List.of());
    this.operatorId = Objects.requireNonNull(operatorId);
    this.roles = new TreeSet<>(roles).toArray(String[]::new);
    this.identities = new TreeSet<>(identities).toArray(String[]::new);
    this.authenticatedAt = Objects.requireNonNull(authenticatedAt);
    this.idpAuthenticatedAt = idpAuthenticatedAt;
    setAuthenticated(true);
  }

  public UUID operatorId() {
    return operatorId;
  }

  public Set<String> roles() {
    return Set.of(roles);
  }

  public Set<String> identities() {
    return Set.of(identities);
  }

  public Instant authenticatedAt() {
    return authenticatedAt;
  }

  /** The workforce IdP's {@code auth_time}, when reported. */
  public Optional<Instant> idpAuthenticatedAt() {
    return Optional.ofNullable(idpAuthenticatedAt);
  }

  @Override
  public Object getCredentials() {
    return "";
  }

  @Override
  public Object getPrincipal() {
    return operatorId.toString();
  }

  @Override
  public String getName() {
    return "operator:" + operatorId;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof OperatorAuthentication that
        && operatorId.equals(that.operatorId)
        && java.util.Arrays.equals(roles, that.roles)
        && java.util.Arrays.equals(identities, that.identities)
        && authenticatedAt.equals(that.authenticatedAt)
        && Objects.equals(idpAuthenticatedAt, that.idpAuthenticatedAt);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        operatorId,
        java.util.Arrays.hashCode(roles),
        java.util.Arrays.hashCode(identities),
        authenticatedAt,
        idpAuthenticatedAt);
  }

  /** For logging only: never includes identifiers beyond the operator id. */
  @Override
  public String toString() {
    return "OperatorAuthentication[" + operatorId + ", roles=" + String.join(",", roles) + "]";
  }
}
