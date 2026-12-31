package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.AssessmentDirectory;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MyMembership;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.NewInvitation;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.TenantMembership;
import com.psc.core.identityaccess.internal.persistence.SignatoryStore;
import com.psc.core.identityaccess.internal.stepup.StepUpBinding;
import com.psc.core.identityaccess.internal.stepup.StepUpVerifier;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.CorrelationId;
import com.psc.core.shared.web.StoredText;
import com.psc.core.tenancy.ProductDirectory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Membership grants, revocation and guest acceptance (ADR-0009 rev 3, ADR-0032 §9). Requests are
 * validated first; the step-up assertion is verified against the exact request before any change.
 */
@Service
class MembershipGrants {

  /** OpenAPI grantMembership scope. */
  record Scope(
      @Size(max = 500) List<@NotNull @Pattern(regexp = "^[0-9a-fA-F-]{36}$") String> productIds,
      @Size(max = 100)
          List<@NotNull @Pattern(regexp = "^[0-9a-fA-F-]{36}$") String> assessmentIds) {}

  /** OpenAPI grantMembership body. */
  record Grant(
      @NotBlank @Email @Size(max = 254) @Pattern(regexp = "^[!-~]+@[!-~]+$") String email,
      @NotNull @Pattern(regexp = "member|external_assessor|lab|partner") String kind,
      @NotNull @Size(min = 1, max = 12) List<@NotBlank @Size(max = 64) String> roles,
      @Valid Scope scope,
      @NotBlank @Size(max = 64) String validTo,
      UUID identityProviderId) {}

  static final Duration GUEST_MAX = Duration.ofDays(90);
  static final Duration MEMBER_MAX = Duration.ofDays(365);
  static final Duration INVITATION_TTL = Duration.ofDays(7);

  /** Roles a kind may receive (least privilege for guests). */
  static final Map<String, Set<String>> ROLES_BY_KIND =
      Map.of(
          "member",
          Set.of(
              "org_admin",
              "compliance_manager",
              "security_manager",
              "product_owner",
              "evidence_contributor",
              "security_tester",
              "internal_assessor",
              "readonly_auditor"),
          "external_assessor",
          Set.of("external_assessor", "readonly_auditor"),
          "lab",
          Set.of("lab_reviewer", "readonly_auditor"),
          "partner",
          Set.of("evidence_contributor", "readonly_auditor"));

  private final IdentityRepository identities;
  private final ProductDirectory products;
  private final AssessmentDirectory assessments;
  private final SignatoryStore signatories;
  private final StepUpVerifier verifier;
  private final SessionRevoker sessions;
  private final AuditLog audit;
  private final Outbox outbox;
  private final Clock clock;
  private final JsonMapper json;

  MembershipGrants(
      IdentityRepository identities,
      ProductDirectory products,
      AssessmentDirectory assessments,
      SignatoryStore signatories,
      StepUpVerifier verifier,
      SessionRevoker sessions,
      AuditLog audit,
      Outbox outbox,
      Clock clock,
      JsonMapper json) {
    this.identities = identities;
    this.products = products;
    this.assessments = assessments;
    this.signatories = signatories;
    this.verifier = verifier;
    this.sessions = sessions;
    this.audit = audit;
    this.outbox = outbox;
    this.clock = clock;
    this.json = json;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> grant(Grant grant, JsonNode raw, String stepUp) {
    Scopes.requireTenantWide();
    UUID admin = currentUser();
    StoredText.requireDetail(grant.email());
    String email = grant.email().toLowerCase(Locale.ROOT);
    if (identities.currentUserEmail(admin).map(email::equals).orElse(false)) {
      throw ApiException.forbidden("SELF_GRANT", "You cannot grant a membership to yourself");
    }
    boolean guest = !"member".equals(grant.kind());
    Set<String> allowed = ROLES_BY_KIND.get(grant.kind());
    for (String role : grant.roles()) {
      if (Role.fromCode(role).isEmpty() || !allowed.contains(role)) {
        throw ApiException.badRequest("ROLE_NOT_ALLOWED", "Role not allowed for this kind");
      }
    }
    String scopeJson = scopeJson(grant);
    if (grant.roles().contains(Role.ORG_ADMIN.code()) && !scopeJson.contains("\"tenant\"")) {
      throw ApiException.badRequest(
          "ADMIN_MUST_BE_TENANT_WIDE", "Tenant administrators cannot be limited to products");
    }
    OffsetDateTime validTo = validTo(grant.validTo(), guest ? GUEST_MAX : MEMBER_MAX);
    UUID idp = guest ? guestIdp(grant) : memberIdp(grant);
    StepUpVerifier.Verified verified =
        verifier.verify(new StepUpBinding("grantMembership", "memberships", "new", raw), stepUp);
    identities.lockTenantAdministration(); // two administrators inviting the same person at once
    if (identities.hasOpenInvitation(email)) {
      throw ApiException.conflict("INVITATION_OPEN", "This person has an open invitation already");
    }
    OffsetDateTime now = OffsetDateTime.now(clock);
    UUID invitation =
        identities.insertInvitation(
            new NewInvitation(
                idp,
                guest,
                guest ? admin : null,
                email,
                grant.kind(),
                List.copyOf(new HashSet<>(grant.roles())),
                scopeJson,
                validTo,
                now.plus(INVITATION_TTL),
                admin));
    Map<String, String> details = new HashMap<>(verified.auditDetails());
    details.put("kind", grant.kind());
    audit.record(
        "grantMembership", AuditOutcome.SUCCESS, "invitation", invitation.toString(), details);
    outbox.append("membership.granted", "invitation", invitation.toString(), List.of());
    return Map.of(
        "recordedAt", now.withOffsetSameInstant(ZoneOffset.UTC).toString(),
        "invitationId", invitation.toString());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  void revoke(UUID membershipId, String stepUp) {
    Scopes.requireTenantWide();
    identities.lockTenantAdministration();
    TenantMembership target =
        identities
            .tenantMembership(membershipId)
            .filter(TenantMembership::active)
            .orElseThrow(ApiException::notFound);
    if (target.userId().equals(currentUser())) {
      throw ApiException.forbidden("SELF_REVOKE", "You cannot revoke your own membership");
    }
    if (target.roles().contains(Role.ORG_ADMIN.code())
        && identities.activeWithRoleExcluding(Role.ORG_ADMIN.code(), membershipId) == 0) {
      throw ApiException.conflict("LAST_ADMIN", "The last tenant administrator cannot be revoked");
    }
    StepUpVerifier.Verified verified =
        verifier.verify(
            StepUpBinding.of("revokeMembership", "membership", membershipId.toString()), stepUp);
    identities.endMembership(membershipId);
    boolean signed = signatories.end(membershipId, currentUser());
    identities.cancelInvitationsOf(target.userId(), currentUser());
    Map<String, String> details = new HashMap<>(verified.auditDetails());
    details.put("testingSignatoryEnded", Boolean.toString(signed));
    details.put(
        "sessionsRevoked",
        Integer.toString(sessions.revokeForMembership(target.userId(), membershipId)));
    audit.record(
        "revokeMembership", AuditOutcome.SUCCESS, "membership", membershipId.toString(), details);
    outbox.append(
        "membership.revoked",
        "membership",
        membershipId.toString(),
        List.of(target.userId().toString()));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  void cancel(UUID invitationId) {
    Scopes.requireTenantWide();
    if (!identities.cancelInvitation(invitationId, currentUser())) {
      throw ApiException.notFound();
    }
    audit.record(
        "cancelInvitation", AuditOutcome.SUCCESS, "invitation", invitationId.toString(), Map.of());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  MyMembership accept(UUID invitationId, String stepUp) {
    StepUpVerifier.Verified verified =
        verifier.verify(
            StepUpBinding.of("acceptInvitation", "invitation", invitationId.toString()), stepUp);
    MyMembership accepted =
        identities
            .acceptGuestInvitation(invitationId, CorrelationId.current())
            .orElseThrow(ApiException::notFound);
    Map<String, String> details = new HashMap<>(verified.auditDetails());
    details.put("guestTenant", accepted.tenantId().toString());
    audit.record(
        "acceptInvitation",
        AuditOutcome.SUCCESS,
        "membership",
        accepted.membershipId().toString(),
        details);
    return accepted;
  }

  private String scopeJson(Grant grant) {
    Scope scope = grant.scope();
    Set<UUID> productIds = scope == null ? Set.of() : ids(scope.productIds(), "UNKNOWN_PRODUCT");
    Set<UUID> assessmentIds =
        scope == null ? Set.of() : ids(scope.assessmentIds(), "UNKNOWN_ASSESSMENT");
    if (scope != null && productIds.isEmpty() && assessmentIds.isEmpty()) {
      // An empty limit is a mistake and never means everything.
      throw ApiException.badRequest("EMPTY_SCOPE", "The limit names no product and no assessment");
    }
    if (!productIds.isEmpty() && !assessmentIds.isEmpty()) {
      throw ApiException.badRequest(
          "ONE_KIND_OF_SCOPE", "Access is limited to products or to assessments, not to both");
    }
    if (!assessmentIds.isEmpty()) {
      // Only what an outside assessor does is released for this scope; V40 checks it too.
      if (!"external_assessor".equals(grant.kind())
          || !List.of("external_assessor").equals(grant.roles())) {
        throw ApiException.badRequest(
            "ASSESSOR_ONLY", "Only outside assessors are limited to single assessments");
      }
      if (!assessments.allExist(assessmentIds)) {
        throw unknown("UNKNOWN_ASSESSMENT");
      }
      return scopeJson("assessments", "assessmentIds", assessmentIds);
    }
    if (!productIds.isEmpty()) {
      if (!products.allExist(productIds)) {
        throw unknown("UNKNOWN_PRODUCT");
      }
      return scopeJson("products", "productIds", productIds);
    }
    return "{\"type\":\"tenant\"}";
  }

  private String scopeJson(String type, String field, Set<UUID> ids) {
    return json.writeValueAsString(
        Map.of("type", type, field, ids.stream().map(UUID::toString).sorted().toList()));
  }

  private static Set<UUID> ids(List<String> given, String code) {
    Set<UUID> ids = new HashSet<>();
    if (given != null) {
      for (String id : given) {
        try {
          ids.add(UUID.fromString(id));
        } catch (IllegalArgumentException e) {
          throw unknown(code);
        }
      }
    }
    return ids;
  }

  private static ApiException unknown(String code) {
    return ApiException.badRequest(code, "The scope names something that does not exist");
  }

  private OffsetDateTime validTo(String value, Duration max) {
    OffsetDateTime parsed;
    try {
      parsed = OffsetDateTime.parse(value);
    } catch (DateTimeParseException e) {
      throw ApiException.badRequest("INVALID_VALID_TO", "validTo is not a date-time");
    }
    OffsetDateTime now = OffsetDateTime.now(clock);
    if (!parsed.isAfter(now) || parsed.isAfter(now.plus(max))) {
      throw ApiException.badRequest("INVALID_VALID_TO", "validTo is outside the allowed period");
    }
    return parsed;
  }

  private UUID memberIdp(Grant grant) {
    List<UUID> idps = identities.tenantIdentityProviders();
    if (grant.identityProviderId() != null) {
      if (!idps.contains(grant.identityProviderId())) {
        throw ApiException.badRequest("UNKNOWN_IDP", "Unknown identity provider");
      }
      return grant.identityProviderId();
    }
    if (idps.size() != 1) {
      throw ApiException.badRequest("IDP_REQUIRED", "identityProviderId is required");
    }
    return idps.get(0);
  }

  private static UUID guestIdp(Grant grant) {
    if (grant.identityProviderId() != null) {
      throw ApiException.badRequest("IDP_NOT_ALLOWED", "Guests sign in through their own IdP");
    }
    return null;
  }

  private static UUID currentUser() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
