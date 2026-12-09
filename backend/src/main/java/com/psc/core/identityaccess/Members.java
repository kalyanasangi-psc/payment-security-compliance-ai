package com.psc.core.identityaccess;

import com.psc.core.shared.security.Role;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Public identity API: active members of the active tenant (RLS-scoped). */
public interface Members {

  /** An active membership of a user in the active tenant. */
  record Member(UUID userId, Set<Role> roles, boolean tenantWide, Set<UUID> productIds) {

    public Member {
      roles = Set.copyOf(roles);
      productIds = Set.copyOf(productIds);
    }

    public boolean canAccessProduct(UUID productId) {
      return tenantWide || productIds.contains(productId);
    }
  }

  /** The user's active membership in the active tenant, if any. */
  Optional<Member> activeMember(UUID userId);
}
