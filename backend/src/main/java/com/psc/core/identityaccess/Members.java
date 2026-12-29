package com.psc.core.identityaccess;

import com.psc.core.shared.security.Role;
import java.util.List;
import java.util.Map;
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

  /** A member with the address to tell them apart by. */
  record Contact(Member member, String email) {}

  /** The active members with one of the roles and access to the product, by email. */
  List<Contact> activeContacts(UUID productId, Set<Role> roles);

  /**
   * The addresses of these users, for showing who did something. A user the active tenant does not
   * know (RLS), or one without an address, is left out.
   */
  Map<UUID, String> emails(Set<UUID> userIds);

  /** The active tenant-wide administrators. */
  List<Member> administrators();

  /** Who asked for this key recovery, while it waits for a decision. */
  Optional<UUID> openRecoveryRequester(UUID recoveryRequestId);

  /** The user's active membership in the active tenant, if any. */
  Optional<Member> activeMember(UUID userId);
}
