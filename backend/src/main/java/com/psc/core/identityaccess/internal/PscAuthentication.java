package com.psc.core.identityaccess.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/**
 * The authentication kept in the server-side session after sign-in. Holds identifiers only: no IdP
 * tokens, claims or email. Roles are loaded from the membership on every request.
 */
final class PscAuthentication extends AbstractAuthenticationToken {

  private static final long serialVersionUID = 1L;

  private final UUID userId;
  private final UUID tenantId;
  private final UUID membershipId;
  private final Instant authenticatedAt;
  private final Instant idpAuthenticatedAt;

  PscAuthentication(UUID userId, UUID tenantId, UUID membershipId, Instant authenticatedAt) {
    this(userId, tenantId, membershipId, authenticatedAt, null);
  }

  /**
   * @param idpAuthenticatedAt the IdP's {@code auth_time} (when the user last actually
   *     authenticated at the IdP), or null when the IdP did not report it
   */
  PscAuthentication(
      UUID userId,
      UUID tenantId,
      UUID membershipId,
      Instant authenticatedAt,
      Instant idpAuthenticatedAt) {
    super(List.of());
    this.userId = userId;
    this.tenantId = tenantId;
    this.membershipId = membershipId;
    this.authenticatedAt = authenticatedAt;
    this.idpAuthenticatedAt = idpAuthenticatedAt;
    setAuthenticated(true);
  }

  UUID userId() {
    return userId;
  }

  UUID tenantId() {
    return tenantId;
  }

  UUID membershipId() {
    return membershipId;
  }

  Instant authenticatedAt() {
    return authenticatedAt;
  }

  /** IdP authentication time ({@code auth_time}); empty when the IdP did not report it. */
  java.util.Optional<Instant> idpAuthenticatedAt() {
    return java.util.Optional.ofNullable(idpAuthenticatedAt);
  }

  /** Same user and sign-in time, different active membership (tenant switch). */
  PscAuthentication withMembership(UUID newTenantId, UUID newMembershipId) {
    return new PscAuthentication(
        userId, newTenantId, newMembershipId, authenticatedAt, idpAuthenticatedAt);
  }

  @Override
  public Object getCredentials() {
    return "";
  }

  @Override
  public Object getPrincipal() {
    return userId.toString();
  }

  @Override
  public String getName() {
    return userId.toString();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PscAuthentication that
        && userId.equals(that.userId)
        && tenantId.equals(that.tenantId)
        && membershipId.equals(that.membershipId)
        && authenticatedAt.equals(that.authenticatedAt)
        && java.util.Objects.equals(idpAuthenticatedAt, that.idpAuthenticatedAt);
  }

  @Override
  public int hashCode() {
    return java.util.Objects.hash(
        userId, tenantId, membershipId, authenticatedAt, idpAuthenticatedAt);
  }
}
