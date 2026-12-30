package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.TenantMember;
import com.psc.core.identityaccess.internal.persistence.SignatoryStore;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Membership endpoints. Grant and revoke need WebAuthn step-up (increment 1.2b). */
@RestController
@RequestMapping("/api/v1")
class MembershipController {

  /**
   * OpenAPI {@code Membership}; {@code active} marks the one this session is using, and only of
   * that one the scope is known here.
   */
  record MembershipView(
      UUID membershipId,
      String tenantName,
      String kind,
      List<String> roles,
      OffsetDateTime validTo,
      boolean active,
      Boolean singleAssessments) {}

  private final IdentityRepository identities;
  private final MembershipGrants grants;
  private final TestingSignatories signatories;
  private final SignatoryStore namings;
  private final Bodies bodies;
  private final Idempotency idempotency;

  MembershipController(
      IdentityRepository identities,
      MembershipGrants grants,
      TestingSignatories signatories,
      SignatoryStore namings,
      Bodies bodies,
      Idempotency idempotency) {
    this.identities = identities;
    this.grants = grants;
    this.signatories = signatories;
    this.namings = namings;
    this.bodies = bodies;
    this.idempotency = idempotency;
  }

  @GetMapping("/me/memberships")
  @Authz("listMyMemberships")
  @Transactional(readOnly = true)
  public List<MembershipView> myMemberships() {
    TenantContext context = TenantContextHolder.require();
    context.userId().orElseThrow(ApiException::unauthorized);
    UUID active = context.membershipId().orElse(null);
    return identities.userMemberships().stream()
        .map(m ->
            new MembershipView(
                m.membershipId(),
                m.tenantName(),
                m.kind(),
                m.roles(),
                m.validTo(),
                m.membershipId().equals(active),
                m.membershipId().equals(active) ? context.limitedToAssessments() : null))
        .toList();
  }

  @GetMapping("/memberships")
  @Authz("listTenantMemberships")
  @Transactional(readOnly = true)
  public Page<MemberView> tenantMemberships(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Scopes.requireTenantWide();
    int size = Cursors.limit(limit);
    List<TenantMember> rows =
        identities.tenantMembers(Cursors.decodeUuid(cursor).orElse(null), size);
    java.util.Map<UUID, Integer> keys = identities.memberCredentialStatus();
    java.util.Map<UUID, SignatoryStore.Naming> named =
        namings.live().stream()
            .collect(java.util.stream.Collectors.toMap(n -> n.membershipId(), n -> n));
    UUID me = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    List<MemberView> views =
        rows.stream()
            .limit(size)
            .map(m ->
                new MemberView(
                    m.membershipId(),
                    m.userId(),
                    m.email(),
                    m.kind(),
                    m.roles(),
                    m.validTo(),
                    keys.getOrDefault(m.userId(), 0),
                    m.productIds(),
                    m.assessmentIds(),
                    m.ended(),
                    state(named.get(m.membershipId())),
                    named.containsKey(m.membershipId())
                        && named.get(m.membershipId()).proposedBy().equals(me)))
            .toList();
    String next =
        rows.size() > size ? Cursors.encode(rows.get(size - 1).membershipId().toString()) : null;
    return new Page<>(views, next);
  }

  /** A member of the active tenant with the number of active security keys (no key data). */
  record MemberView(
      UUID membershipId,
      UUID userId,
      String email,
      String kind,
      List<String> roles,
      OffsetDateTime validTo,
      int activeCredentials,
      List<UUID> productIds,
      List<UUID> assessmentIds,
      boolean ended,
      String testingSignatory,
      boolean signatoryProposedByMe) {}

  private static String state(SignatoryStore.Naming naming) {
    return naming == null ? "none" : naming.confirmed() ? "confirmed" : "proposed";
  }

  /** Body of designateTestingSignatory. */
  record SignatoryDecision(@NotNull @Pattern(regexp = "^(approve|reject)$") String decision) {}

  /** Two administrators name who may sign permissions for security tests (ADR-0022). */
  @PostMapping("/memberships/{membershipId}/testing-signatory")
  @Authz("designateTestingSignatory")
  @Transactional
  public ResponseEntity<Object> designateTestingSignatory(
      @PathVariable UUID membershipId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    boolean approve = "approve".equals(bodies.bind(raw, SignatoryDecision.class).decision());
    return idempotency.execute(
        "designateTestingSignatory:" + membershipId,
        key,
        raw,
        HttpStatus.OK,
        () -> signatories.decide(membershipId, approve, raw, stepUp));
  }

  /**
   * Grants a membership as an invitation (ADR-0032 §9): members are bound to the tenant's IdP and
   * join at next sign-in; guests are bound to the email and accept explicitly with step-up.
   */
  @PostMapping("/memberships")
  @Authz("grantMembership")
  @Transactional
  public ResponseEntity<Object> grantMembership(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    MembershipGrants.Grant grant = bodies.bind(raw, MembershipGrants.Grant.class);
    return idempotency.execute(
        "grantMembership", key, raw, HttpStatus.CREATED, () -> grants.grant(grant, raw, stepUp));
  }

  /** Ends a membership now and deletes the sessions using it (step-up). */
  @DeleteMapping("/memberships/{membershipId}")
  @Authz("revokeMembership")
  @Transactional
  public ResponseEntity<Void> revokeMembership(
      @PathVariable UUID membershipId,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    grants.revoke(membershipId, stepUp);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/me/invitations")
  @Authz("listMyInvitations")
  @Transactional(readOnly = true)
  public List<IdentityRepository.GuestInvitation> myInvitations() {
    return identities.myGuestInvitations();
  }

  /** Accepts a guest invitation (step-up); creates a non-home membership. */
  @PostMapping("/me/invitations/{invitationId}/acceptance")
  @Authz("acceptInvitation")
  @Transactional
  public ResponseEntity<MembershipView> acceptInvitation(
      @PathVariable UUID invitationId,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    IdentityRepository.MyMembership accepted = grants.accept(invitationId, stepUp);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            new MembershipView(
                accepted.membershipId(),
                accepted.tenantName(),
                accepted.kind(),
                accepted.roles(),
                accepted.validTo(),
                false,
                null));
  }

  /** The company's open invitations: addresses of people outside it, for administrators only. */
  @GetMapping("/invitations")
  @Authz("listInvitations")
  @Transactional(readOnly = true)
  public Page<IdentityRepository.OpenInvitation> invitations(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Scopes.requireTenantWide();
    int size = Cursors.limit(limit);
    Cursors.TimeKey before = Cursors.decodeTimeKey(cursor).orElse(null);
    List<IdentityRepository.OpenInvitation> rows =
        identities.openInvitations(
            before == null ? null : before.time(), before == null ? null : before.id(), size + 1);
    if (rows.size() <= size) {
      return new Page<>(rows, null);
    }
    IdentityRepository.OpenInvitation last = rows.get(size - 1);
    return new Page<>(rows.subList(0, size), Cursors.encode(last.createdAt(), last.invitationId()));
  }

  /** Cancels a pending invitation of the active tenant (stopping access needs no step-up). */
  @DeleteMapping("/invitations/{invitationId}")
  @Authz("cancelInvitation")
  @Transactional
  public ResponseEntity<Void> cancelInvitation(@PathVariable UUID invitationId) {
    grants.cancel(invitationId);
    return ResponseEntity.noContent().build();
  }
}
