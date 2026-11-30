package com.psc.core.shared.security;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant and principal for the current request, built by Core from the server-side session
 * (ADR-0008, ADR-0021). Never derived from request parameters, headers or token claims.
 *
 * @param tenantId active tenant
 * @param userId signed-in user, or empty for a system binding during sign-in
 * @param membershipId active membership, or empty for a system binding during sign-in
 * @param roles roles of the active membership
 * @param tenantWide true when the membership covers the whole tenant
 * @param productScope products a non-tenant-wide membership is limited to (may be empty: no access)
 */
public record TenantContext(
    UUID tenantId,
    Optional<UUID> userId,
    Optional<UUID> membershipId,
    Set<Role> roles,
    boolean tenantWide,
    Set<UUID> productScope) {

  public TenantContext {
    Objects.requireNonNull(tenantId, "tenantId");
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(membershipId, "membershipId");
    roles = Set.copyOf(roles);
    productScope = Set.copyOf(productScope);
  }

  /** ABAC check: may this membership see the product. */
  public boolean canAccessProduct(UUID productId) {
    return tenantWide || productScope.contains(productId);
  }

  public boolean hasAnyRole(Set<Role> allowed) {
    for (Role role : roles) {
      if (allowed.contains(role)) {
        return true;
      }
    }
    return false;
  }
}
