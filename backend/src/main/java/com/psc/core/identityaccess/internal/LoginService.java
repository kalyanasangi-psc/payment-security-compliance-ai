package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.IdpRef;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.Invitation;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MembershipRef;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Binds an authenticated OIDC identity to a platform user and home membership (ADR-0009).
 *
 * <ul>
 *   <li>The tenant comes from the IdP mapping, never from token claims.
 *   <li>Users are keyed by (IdP, subject); the same email from another IdP is another user.
 *   <li>A new user is admitted only through a pending invitation for the same IdP and a verified
 *       email. There is no just-in-time provisioning and no email linking.
 * </ul>
 */
@Service
class LoginService {

  /** Outcome of a sign-in attempt. */
  sealed interface Result permits Admitted, Denied {}

  /** Admitted with this session authentication. */
  record Admitted(PscAuthentication authentication) implements Result {}

  /** Denied for this audit reason. */
  record Denied(String reason) implements Result {}

  /** The verified identity presented by the IdP. */
  record Identity(
      String issuer,
      String subject,
      String email,
      boolean emailVerified,
      String idp,
      Instant authTime) {}

  private final IdentityRepository identities;
  private final TransactionTemplate transactions;
  private final AuditLog audit;
  private final Clock clock;

  LoginService(
      IdentityRepository identities,
      TransactionTemplate transactions,
      AuditLog audit,
      Clock clock) {
    this.identities = identities;
    this.transactions = transactions;
    this.audit = audit;
    this.clock = clock;
  }

  Result complete(Identity identity) {
    Optional<IdpRef> idp =
        transactions.execute(
            s -> identities.findIdentityProvider(identity.issuer(), identity.idp()));
    if (idp == null || idp.isEmpty()) {
      audit.recordPlatform("login", AuditOutcome.DENIED, Map.of("reason", "unknown_idp"));
      return new Denied("unknown_idp");
    }
    IdpRef ref = idp.get();
    return TenantContextHolder.callInTenant(
        ref.tenantId(), () -> transactions.execute(s -> admit(ref, identity)));
  }

  private Result admit(IdpRef idp, Identity identity) {
    Optional<UUID> existing = identities.findUser(idp.id(), identity.subject());
    if (existing.isPresent()) {
      if (identity.email() != null && !identity.email().isBlank()) {
        identities.updateEmail(
            existing.get(), identity.email().toLowerCase(Locale.ROOT), identity.emailVerified());
      }
      return identities
          .activeMembershipOfUser(existing.get())
          .<Result>map(m -> admitted(existing.get(), m, "existing_user", identity.authTime()))
          .orElseGet(() -> readmit(idp, existing.get(), identity));
    }
    if (!identity.emailVerified() || identity.email() == null || identity.email().isBlank()) {
      return denied("email_not_verified");
    }
    String email = identity.email().toLowerCase(Locale.ROOT);
    Optional<Invitation> invitation = identities.lockInvitation(idp.id(), email);
    if (invitation.isEmpty()) {
      return denied("not_invited");
    }
    UUID userId = identities.insertUser(idp.id(), identity.subject(), email);
    identities.updateEmail(userId, email, true);
    identities.insertHomeMembership(userId, invitation.get());
    identities.markInvitationAccepted(invitation.get().id());
    return identities
        .activeMembershipOfUser(userId)
        .<Result>map(m -> admitted(userId, m, "invitation_accepted", identity.authTime()))
        .orElseGet(() -> denied("membership_not_active"));
  }

  /**
   * Somebody whose access ended comes back by a new invitation, as guests do on acceptance: with
   * its roles, products and end, and nothing of the earlier ones.
   */
  private Result readmit(IdpRef idp, UUID userId, Identity identity) {
    if (!identity.emailVerified() || identity.email() == null || identity.email().isBlank()) {
      return denied("no_active_membership");
    }
    Optional<Invitation> invitation =
        identities.lockInvitation(idp.id(), identity.email().toLowerCase(Locale.ROOT));
    if (invitation.isEmpty() || !identities.renewHomeMembership(userId, invitation.get())) {
      return denied("no_active_membership");
    }
    identities.markInvitationAccepted(invitation.get().id());
    return identities
        .activeMembershipOfUser(userId)
        .<Result>map(m -> admitted(userId, m, "invitation_accepted", identity.authTime()))
        .orElseGet(() -> denied("membership_not_active"));
  }

  private Result admitted(UUID userId, MembershipRef membership, String how, Instant authTime) {
    PscAuthentication authentication =
        new PscAuthentication(
            userId, membership.tenantId(), membership.id(), clock.instant(), authTime);
    TenantContextHolder.callAs(
        TenantContextFilter.contextOf(authentication, membership),
        () -> {
          audit.record(
              "login", AuditOutcome.SUCCESS, "user", userId.toString(), Map.of("via", how));
          return null;
        });
    return new Admitted(authentication);
  }

  private Result denied(String reason) {
    audit.record("login", AuditOutcome.DENIED, null, null, Map.of("reason", reason));
    return new Denied(reason);
  }
}
