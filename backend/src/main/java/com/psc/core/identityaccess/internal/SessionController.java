package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MyMembership;
import com.psc.core.identityaccess.internal.stepup.StepUpBinding;
import com.psc.core.identityaccess.internal.stepup.StepUpVerifier;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/** Session endpoints of the BFF (ADR-0028): CSRF token, refresh, active-membership switch. */
@RestController
@RequestMapping("/api/v1/auth")
class SessionController {

  /** Body of switchActiveMembership. */
  record SwitchRequest(@NotNull UUID membershipId) {}

  /** CSRF token for the X-CSRF-Token header. */
  record CsrfResponse(String token) {}

  private final EncryptedSessionAuthorizedClientRepository authorizedClients;
  private final SessionSupport sessions;
  private final IdentityRepository identities;
  private final TransactionTemplate transactions;
  private final AuditLog audit;
  private final StepUpVerifier verifier;
  private final Bodies bodies;
  private final RestClientRefreshTokenTokenResponseClient refreshClient =
      new RestClientRefreshTokenTokenResponseClient();

  SessionController(
      EncryptedSessionAuthorizedClientRepository authorizedClients,
      SessionSupport sessions,
      IdentityRepository identities,
      TransactionTemplate transactions,
      AuditLog audit,
      StepUpVerifier verifier,
      Bodies bodies) {
    this.authorizedClients = authorizedClients;
    this.sessions = sessions;
    this.identities = identities;
    this.transactions = transactions;
    this.audit = audit;
    this.verifier = verifier;
    this.bodies = bodies;
  }

  @GetMapping("/csrf")
  @Authz("getCsrfToken")
  public CsrfResponse csrf(HttpServletRequest request) {
    CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
    if (token == null) {
      throw ApiException.unauthorized();
    }
    return new CsrfResponse(token.getToken());
  }

  /**
   * Re-validates the session with the IdP (refresh-token grant, rotated by the IdP), then issues a
   * new session id and CSRF token. The absolute lifetime is not extended.
   */
  @PostMapping("/refresh")
  @Authz("refreshSession")
  public ResponseEntity<Void> refresh(HttpServletRequest request, HttpServletResponse response) {
    PscAuthentication current = current();
    OAuth2AuthorizedClient client =
        authorizedClients.loadAuthorizedClient(SecurityConfig.REGISTRATION_ID, current, request);
    if (client == null || client.getRefreshToken() == null) {
      return revoke(request, "no_refresh_token");
    }
    OAuth2AccessTokenResponse tokens;
    try {
      tokens =
          refreshClient.getTokenResponse(
              new OAuth2RefreshTokenGrantRequest(
                  client.getClientRegistration(),
                  client.getAccessToken(),
                  client.getRefreshToken()));
    } catch (OAuth2AuthorizationException | RestClientException e) {
      return revoke(request, "idp_refused");
    }
    authorizedClients.saveAuthorizedClient(
        new OAuth2AuthorizedClient(
            client.getClientRegistration(),
            client.getPrincipalName(),
            tokens.getAccessToken(),
            tokens.getRefreshToken() != null ? tokens.getRefreshToken() : client.getRefreshToken()),
        current,
        request,
        response);
    sessions.rotate(current, request, response);
    audit.recordIndependently("refreshSession", AuditOutcome.SUCCESS, null, null, Map.of());
    return ResponseEntity.noContent().build();
  }

  /**
   * Switches the active membership. Home memberships switch directly; entering a non-home tenant
   * requires WebAuthn step-up, which arrives in increment 1.2b, so it is refused until then.
   */
  @PostMapping("/active-membership")
  @Authz("switchActiveMembership")
  public ResponseEntity<Void> switchActiveMembership(
      @RequestHeader("Idempotency-Key") UUID idempotencyKey,
      @RequestBody JsonNode raw,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp,
      HttpServletRequest request,
      HttpServletResponse response) {
    SwitchRequest body = bodies.bind(raw, SwitchRequest.class);
    PscAuthentication current = current();
    MyMembership target =
        transactions.execute(s -> identities.userMemberships()).stream()
            .filter(m -> m.membershipId().equals(body.membershipId()))
            .findFirst()
            .orElseThrow(ApiException::notFound);
    Map<String, String> details = new java.util.HashMap<>();
    details.put("fromTenant", current.tenantId().toString());
    if (!target.home()) {
      // Entering a non-home tenant needs a step-up bound to this membership (ADR-0009 rev 3).
      if (stepUp == null || stepUp.isBlank()) {
        audit.recordIndependently(
            "switchActiveMembership",
            AuditOutcome.DENIED,
            "membership",
            target.membershipId().toString(),
            Map.of("reason", "step_up_required"));
        throw AuthorizationInterceptor.stepUpRequired();
      }
      StepUpVerifier.Verified verified =
          transactions.execute(s ->
              verifier.verify(
                  new StepUpBinding(
                      "switchActiveMembership",
                      "membership",
                      target.membershipId().toString(),
                      raw),
                  stepUp));
      details.putAll(verified.auditDetails());
    }
    PscAuthentication switched = current.withMembership(target.tenantId(), target.membershipId());
    sessions.rotate(switched, request, response);

    audit.recordIndependently(
        "switchActiveMembership",
        AuditOutcome.SUCCESS,
        "membership",
        target.membershipId().toString(),
        details);
    if (!target.tenantId().equals(current.tenantId())) {
      // Also record the entry in the target tenant's own audit trail.
      TenantContextHolder.callAs(
          new TenantContext(
              target.tenantId(),
              Optional.of(current.userId()),
              Optional.of(target.membershipId()),
              Set.of(),
              false,
              Set.of()),
          () -> {
            audit.recordIndependently(
                "switchActiveMembership",
                AuditOutcome.SUCCESS,
                "membership",
                target.membershipId().toString(),
                details);
            return null;
          });
    }
    return ResponseEntity.noContent().build();
  }

  private ResponseEntity<Void> revoke(HttpServletRequest request, String reason) {
    if (TenantContextHolder.current().isPresent()) {
      audit.recordIndependently(
          "refreshSession", AuditOutcome.DENIED, null, null, Map.of("reason", reason));
    }
    SecurityContextHolder.clearContext();
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.invalidate();
    }
    throw ApiException.unauthorized();
  }

  private static PscAuthentication current() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication instanceof PscAuthentication psc) {
      return psc;
    }
    throw ApiException.unauthorized();
  }
}
