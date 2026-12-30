package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.StepUp;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.TenantMembership;
import com.psc.core.identityaccess.internal.persistence.SignatoryStore;
import com.psc.core.identityaccess.internal.persistence.SignatoryStore.Naming;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Two administrators name who may sign permissions for security tests, and neither names themself
 * (ADR-0022). One administrator is enough to end it.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TestingSignatories {

  private static final String ACTION = "designateTestingSignatory";

  private final SignatoryStore store;
  private final IdentityRepository identities;
  private final StepUp stepUp;
  private final AuditLog audit;

  TestingSignatories(
      SignatoryStore store, IdentityRepository identities, StepUp stepUp, AuditLog audit) {
    this.store = store;
    this.identities = identities;
    this.stepUp = stepUp;
    this.audit = audit;
  }

  Map<String, Object> decide(UUID membershipId, boolean approve, JsonNode raw, String assertion) {
    Scopes.requireTenantWide();
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    TenantMembership member =
        identities.tenantMembership(membershipId).orElseThrow(ApiException::notFound);
    Map<String, String> details =
        new HashMap<>(stepUp.verify(ACTION, "membership", membershipId.toString(), raw, assertion));
    identities.lockTenantAdministration();
    String state = approve ? name(member, me) : end(membershipId, me);
    details.put("state", state);
    details.put("user", member.userId().toString());
    audit.record(
        ACTION, AuditOutcome.SUCCESS, "membership", membershipId.toString(), Map.copyOf(details));
    return Map.of("membershipId", membershipId.toString(), "state", state);
  }

  private String name(TenantMembership member, UUID me) {
    if (!member.active()) {
      throw ApiException.notFound();
    }
    Set<UUID> myself = identities.samePeople(Set.of(me));
    if (myself.contains(member.userId())) {
      audit.recordIndependently(
          ACTION,
          AuditOutcome.DENIED,
          "membership",
          member.id().toString(),
          Map.of("reason", "sod_violation"));
      throw ApiException.forbidden("SOD_VIOLATION", "You cannot name yourself");
    }
    boolean fits =
        identities
            .activeMembershipOfUser(member.userId())
            .filter(m -> m.tenantWide() && maySign(m.roles()))
            .isPresent();
    if (!fits) {
      throw ApiException.conflict(
          "SIGNATORY_NOT_ELIGIBLE",
          "Only an administrator or a security manager of the whole company can sign");
    }
    // A proposal of somebody who is no administrator any more does not count.
    Optional<Naming> naming =
        store.live(member.id()).filter(n -> n.confirmed() || administers(n.proposedBy()));
    if (naming.isEmpty()) {
      store.propose(member.id(), member.userId(), me);
      return "proposed";
    }
    if (naming.get().confirmed()) {
      throw ApiException.conflict("SIGNATORY_CHANGED", "This person is named already");
    }
    if (myself.contains(naming.get().proposedBy())) {
      throw ApiException.forbidden("SOD_VIOLATION", "A second administrator has to confirm this");
    }
    if (!store.confirm(naming.get().id(), me)) {
      throw ApiException.conflict("SIGNATORY_CHANGED", "Somebody else changed this; load it again");
    }
    return "confirmed";
  }

  private String end(UUID membershipId, UUID me) {
    if (!store.end(membershipId, me)) {
      throw ApiException.conflict("SIGNATORY_CHANGED", "This person is not named");
    }
    return "none";
  }

  private boolean administers(UUID userId) {
    return identities
        .activeMembershipOfUser(userId)
        .filter(m -> m.tenantWide() && m.roles().contains(Role.ORG_ADMIN.code()))
        .isPresent();
  }

  static boolean maySign(java.util.List<String> roles) {
    return roles.contains(Role.ORG_ADMIN.code()) || roles.contains(Role.SECURITY_MANAGER.code());
  }
}
