package com.psc.core.identityaccess;

import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Public identity API: active members of the active tenant (RLS-scoped). */
public interface Members {

  /** An active membership of a user in the active tenant. */
  record Member(
      UUID userId,
      Set<Role> roles,
      boolean tenantWide,
      Set<UUID> productIds,
      Set<UUID> assessmentIds) {

    public Member {
      roles = Set.copyOf(roles);
      productIds = Set.copyOf(productIds);
      assessmentIds = Set.copyOf(assessmentIds);
    }

    /** The signed-in member. */
    public static Member of(TenantContext context) {
      return new Member(
          context.userId().orElseThrow(ApiException::unauthorized),
          context.roles(),
          context.tenantWide(),
          context.productScope(),
          context.assessmentScope());
    }

    public boolean canAccessProduct(UUID productId) {
      return tenantWide || productIds.contains(productId);
    }

    /** Also for somebody limited to single assessments, for one of theirs. */
    public boolean canAccess(UUID productId, UUID assessmentId) {
      return canAccessProduct(productId) || assessmentIds.contains(assessmentId);
    }
  }

  /** A member with the address to tell them apart by. */
  record Contact(Member member, String email) {}

  /** The active members with one of the roles and access to the product, by email. */
  List<Contact> activeContacts(UUID productId, Set<Role> roles);

  /** The same, and whoever is limited to single assessments with this one among them. */
  List<Contact> activeContacts(UUID productId, UUID assessmentId, Set<Role> roles);

  /**
   * The addresses of these users, for showing who did something. A user the active tenant does not
   * know (RLS), or one without an address, is left out.
   */
  Map<UUID, String> emails(Set<UUID> userIds);

  /**
   * These users and every other account of the company with the same email address: one person may
   * sign in through two identity providers.
   */
  Set<UUID> samePeople(Set<UUID> userIds);

  /** The active tenant-wide administrators. */
  List<Member> administrators();

  /** Who asked for this key recovery, while it waits for a decision. */
  Optional<UUID> openRecoveryRequester(UUID recoveryRequestId);

  /**
   * Whether two administrators named the user to sign permissions for security tests and the user
   * still has the role and the access to the whole company that this needs (ADR-0022).
   */
  boolean testingSignatory(UUID userId);

  /** The user's active membership in the active tenant, if any. */
  Optional<Member> activeMember(UUID userId);
}
