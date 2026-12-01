package com.psc.core.tenancy;

import java.util.Set;
import java.util.UUID;

/** Public tenancy API for other modules: product existence in the active tenant. */
public interface ProductDirectory {

  /** True when every id names a product of the active tenant (RLS-scoped). */
  boolean allExist(Set<UUID> productIds);
}
