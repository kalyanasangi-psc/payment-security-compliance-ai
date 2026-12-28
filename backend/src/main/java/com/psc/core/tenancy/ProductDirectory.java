package com.psc.core.tenancy;

import java.util.Set;
import java.util.UUID;

/** Public tenancy API for other modules: products and environments of the active tenant. */
public interface ProductDirectory {

  /** True when every id names a product of the active tenant (RLS-scoped). */
  boolean allExist(Set<UUID> productIds);

  /** The product of an environment of the active tenant (RLS-scoped), if it exists. */
  java.util.Optional<UUID> productOfEnvironment(UUID environmentId);

  /**
   * The products of an organization of the active tenant (RLS-scoped), empty when there is no such
   * organization. The caller applies the membership's product scope.
   */
  java.util.Optional<Set<UUID>> productsOfOrganization(UUID organizationId);
}
