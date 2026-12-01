package com.psc.core.tenancy;

import java.util.Set;
import java.util.UUID;

/** Public tenancy API for other modules: products and environments of the active tenant. */
public interface ProductDirectory {

  /** True when every id names a product of the active tenant (RLS-scoped). */
  boolean allExist(Set<UUID> productIds);

  /** The product of an environment of the active tenant (RLS-scoped), if it exists. */
  java.util.Optional<UUID> productOfEnvironment(UUID environmentId);
}
