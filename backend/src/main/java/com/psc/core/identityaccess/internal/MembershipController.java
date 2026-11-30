package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.TenantMember;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Membership endpoints. Grant and revoke need WebAuthn step-up (increment 1.2b). */
@RestController
@RequestMapping("/api/v1")
class MembershipController {

  /** OpenAPI {@code Membership}. */
  record MembershipView(
      UUID membershipId,
      String tenantName,
      String kind,
      List<String> roles,
      OffsetDateTime validTo) {}

  private final IdentityRepository identities;

  MembershipController(IdentityRepository identities) {
    this.identities = identities;
  }

  @GetMapping("/me/memberships")
  @Authz("listMyMemberships")
  @Transactional(readOnly = true)
  public List<MembershipView> myMemberships() {
    TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    return identities.userMemberships().stream()
        .map(m ->
            new MembershipView(m.membershipId(), m.tenantName(), m.kind(), m.roles(), m.validTo()))
        .toList();
  }

  @GetMapping("/memberships")
  @Authz("listTenantMemberships")
  @Transactional(readOnly = true)
  public Page<TenantMember> tenantMemberships(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Scopes.requireTenantWide();
    int size = Cursors.limit(limit);
    List<TenantMember> rows =
        identities.tenantMembers(Cursors.decodeUuid(cursor).orElse(null), size);
    if (rows.size() > size) {
      return new Page<>(
          rows.subList(0, size), Cursors.encode(rows.get(size - 1).membershipId().toString()));
    }
    return new Page<>(rows, null);
  }

  /** Refused by the interceptor before this runs; kept fail-closed as a second line. */
  @PostMapping("/memberships")
  @Authz("grantMembership")
  public void grantMembership() {
    throw AuthorizationInterceptor.stepUpRequired();
  }

  /** Refused by the interceptor before this runs; kept fail-closed as a second line. */
  @DeleteMapping("/memberships/{membershipId}")
  @Authz("revokeMembership")
  public void revokeMembership(@PathVariable UUID membershipId) {
    throw AuthorizationInterceptor.stepUpRequired();
  }
}
