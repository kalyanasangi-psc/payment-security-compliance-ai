package com.psc.core.shared.security;

import com.psc.core.shared.web.ApiException;

/** Scope checks shared by controllers. */
public final class Scopes {

  private Scopes() {}

  /** Tenant-wide operations (creates, tenant-wide lists) are refused to scoped memberships. */
  public static void requireTenantWide() {
    if (!TenantContextHolder.require().tenantWide()) {
      throw ApiException.forbidden("SCOPE_TOO_NARROW", "A tenant-wide membership is required");
    }
  }
}
