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
 * @param assessmentScope single assessments an outside assessor is limited to (ADR-0009 amendment)
 */
public record TenantContext(
    UUID tenantId,
    Optional<UUID> userId,
    Optional<UUID> membershipId,
    Set<Role> roles,
    boolean tenantWide,
    Set<UUID> productScope,
    Set<UUID> assessmentScope) {

  public TenantContext {
    Objects.requireNonNull(tenantId, "tenantId");
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(membershipId, "membershipId");
    roles = Set.copyOf(roles);
    productScope = Set.copyOf(productScope);
    assessmentScope = Set.copyOf(assessmentScope);
  }

  /** A context that is not limited to single assessments. */
  public TenantContext(
      UUID tenantId,
      Optional<UUID> userId,
      Optional<UUID> membershipId,
      Set<Role> roles,
      boolean tenantWide,
      Set<UUID> productScope) {
    this(tenantId, userId, membershipId, roles, tenantWide, productScope, Set.of());
  }

  /**
   * ABAC check: may this membership see the product as a whole. Never true for somebody limited to
   * single assessments; {@link #canAccess} is for what belongs to one.
   */
  public boolean canAccessProduct(UUID productId) {
    return tenantWide || productScope.contains(productId);
  }

  /** ABAC check: may this membership see this assessment of this product. */
  public boolean canAccess(UUID productId, UUID assessmentId) {
    return canAccessProduct(productId) || assessmentScope.contains(assessmentId);
  }

  /** Such a membership may use only the operations released for it (AuthorizationInterceptor). */
  public boolean limitedToAssessments() {
    return !assessmentScope.isEmpty();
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
