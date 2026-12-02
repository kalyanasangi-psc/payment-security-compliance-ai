package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.persistence.OperatorStore;
import com.psc.core.shared.security.OperatorRole;
import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

/**
 * Completes a workforce sign-in on the admin listener (ADR-0034 §2–3): the token must come from the
 * configured workforce issuer through the {@code workforce} registration, roles come only from the
 * configured group claim, and an identity without a mapped group is refused.
 */
@Component
class OperatorSignIn implements AuthenticationSuccessHandler, AuthenticationFailureHandler {

  static final String REGISTRATION_ID = "workforce";

  private final OperatorStore operators;
  private final SessionSupport sessions;
  private final ProblemWriter problems;
  private final AuditLog audit;
  private final Clock clock;
  private final String issuer;
  private final String groupClaim;
  private final Map<String, OperatorRole> groupRoles;
  private final String portalUrl;

  OperatorSignIn(
      OperatorStore operators,
      SessionSupport sessions,
      ProblemWriter problems,
      AuditLog audit,
      Clock clock,
      ClientRegistrationRepository registrations,
      @Value("${psc.admin.group-claim:groups}") String groupClaim,
      @Value("${psc.admin.groups.platform-admin:psc-platform-admins}") String platformAdmins,
      @Value("${psc.admin.groups.pack-operator:psc-pack-operators}") String packOperators,
      @Value("${psc.admin.groups.tenant-operator:psc-tenant-operators}") String tenantOperators,
      @Value("${psc.admin.portal-url:/}") String portalUrl) {
    this.operators = operators;
    this.sessions = sessions;
    this.problems = problems;
    this.audit = audit;
    this.clock = clock;
    this.issuer =
        registrations.findByRegistrationId(REGISTRATION_ID).getProviderDetails().getIssuerUri();
    String customer = registrations.findByRegistrationId("psc").getProviderDetails().getIssuerUri();
    // Operator and customer identities must never share an issuer (review 1.3c L4).
    if (customer != null && com.psc.core.shared.security.Issuers.same(customer, this.issuer)) {
      throw new IllegalStateException("the workforce issuer must differ from the customer issuer");
    }
    this.groupClaim = groupClaim;
    this.groupRoles = new LinkedHashMap<>();
    groupRoles.put(platformAdmins, OperatorRole.PLATFORM_ADMIN);
    groupRoles.put(packOperators, OperatorRole.PACK_OPERATOR);
    groupRoles.put(tenantOperators, OperatorRole.TENANT_OPERATOR);
    this.portalUrl = portalUrl;
  }

  /** The configured workforce issuer (tenant IdPs may never use it). */
  String issuer() {
    return issuer;
  }

  @Override
  public void onAuthenticationSuccess(
      HttpServletRequest request, HttpServletResponse response, Authentication authentication)
      throws IOException {
    if (!(authentication instanceof OAuth2AuthenticationToken token)
        || !REGISTRATION_ID.equals(token.getAuthorizedClientRegistrationId())
        || !(token.getPrincipal() instanceof OidcUser user)
        || user.getIssuer() == null
        || !issuer.equals(user.getIssuer().toString())) {
      deny(request, response, "wrong_issuer");
      return;
    }
    Set<String> roles = new HashSet<>();
    Object claim = user.getClaims().get(groupClaim);
    if (claim instanceof Collection<?> groups) {
      for (Object group : groups) {
        OperatorRole role = groupRoles.get(String.valueOf(group));
        if (role != null) {
          roles.add(role.code());
        }
      }
    }
    if (roles.isEmpty()) {
      deny(request, response, "no_operator_role");
      return;
    }
    String email =
        user.getEmail() == null
                || !Boolean.TRUE.equals(user.getEmailVerified())
                // Non-ASCII before folding (review M5, L-1): treated as no verified e-mail.
                || !user.getEmail().chars().allMatch(c -> c < 0x80)
            ? null
            : user.getEmail().toLowerCase(Locale.ROOT);
    java.util.UUID id = operators.upsert(issuer, user.getSubject(), email);
    if (operators.status(id).filter("disabled"::equals).isPresent()) {
      deny(request, response, "disabled");
      return;
    }
    Set<String> identities = new HashSet<>();
    // Namespaced, compared with pack principals (review 1.3c M5): the subject exactly as the
    // workforce IdP issues it; the e-mail only when the IdP verified it.
    String workforce = "workforce:" + user.getSubject();
    if (com.psc.pack.validate.PackValidator.canonicalPrincipal(workforce) == null) {
      deny(request, response, "invalid_subject");
      return;
    }
    identities.add(workforce);
    // A verified e-mail outside the principal format (non-ASCII, unusual characters) counts as no
    // verified e-mail: SOD_UNVERIFIABLE then applies only to packs naming e-mail principals
    // (review M5, findings L-1, L-2).
    if (email != null
        && com.psc.pack.validate.PackValidator.canonicalPrincipal("email:" + email) != null) {
      identities.add("email:" + email);
    }
    sessions.rotate(
        new OperatorAuthentication(
            id, roles, identities, clock.instant(), user.getAuthenticatedAt()),
        request,
        response);
    audit.recordPlatform(
        "adminLogin",
        AuditOutcome.SUCCESS,
        Map.of("operator", id.toString(), "roles", String.join(",", roles)));
    response.sendRedirect(portalUrl);
  }

  @Override
  public void onAuthenticationFailure(
      HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
      throws IOException {
    audit.recordPlatform("adminLogin", AuditOutcome.FAILURE, Map.of("reason", "authentication"));
    invalidate(request);
    problems.write(response, HttpStatus.UNAUTHORIZED, "LOGIN_FAILED", "Sign-in failed");
  }

  private void deny(HttpServletRequest request, HttpServletResponse response, String reason)
      throws IOException {
    audit.recordPlatform("adminLogin", AuditOutcome.DENIED, Map.of("reason", reason));
    invalidate(request);
    problems.write(response, HttpStatus.FORBIDDEN, "LOGIN_DENIED", "Sign-in is not permitted");
  }

  private static void invalidate(HttpServletRequest request) {
    SecurityContextHolder.clearContext();
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.invalidate();
    }
  }
}
