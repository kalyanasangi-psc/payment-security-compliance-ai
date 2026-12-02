package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.web.CorrelationId;
import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** Completes sign-in after the IdP callback: admit through {@link LoginService} or deny. */
@Component
class LoginHandlers implements AuthenticationSuccessHandler, AuthenticationFailureHandler {

  private static final Logger LOG = LoggerFactory.getLogger(LoginHandlers.class);

  /** Error codes that mean "no pending login request matched this callback". */
  private static final Set<String> UNMATCHED_REQUEST =
      Set.of("authorization_request_not_found", "invalid_request", "invalid_state_parameter");

  /** Fixed vocabulary for audited failures; the callback's error string is never stored. */
  private static final Set<String> AUDITED_REASONS =
      Set.of(
          "access_denied",
          "invalid_token",
          "invalid_id_token",
          "invalid_nonce",
          "invalid_token_response",
          "invalid_user_info_response",
          "server_error",
          "temporarily_unavailable",
          "authentication_failed");

  private final LoginService logins;
  private final SessionSupport sessions;
  private final ProblemWriter problems;
  private final AuditLog audit;
  private final IdpResolver idps;
  private final String portalUrl;

  LoginHandlers(
      LoginService logins,
      SessionSupport sessions,
      ProblemWriter problems,
      AuditLog audit,
      IdpResolver idps,
      @Value("${psc.portal.url:/}") String portalUrl) {
    this.logins = logins;
    this.sessions = sessions;
    this.problems = problems;
    this.audit = audit;
    this.idps = idps;
    this.portalUrl = portalUrl;
  }

  @Override
  public void onAuthenticationSuccess(
      HttpServletRequest request, HttpServletResponse response, Authentication authentication)
      throws IOException {
    // Only the customer registration completes here; a workforce authorization can never
    // create a customer session (ADR-0034 §2).
    if (!(authentication.getPrincipal() instanceof OidcUser user)
        || !(authentication
            instanceof
            org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
                token)
        || !SecurityConfig.REGISTRATION_ID.equals(token.getAuthorizedClientRegistrationId())) {
      deny(request, response);
      return;
    }
    String issuer = user.getIssuer().toString();
    LoginService.Result result;
    try {
      result =
          logins.complete(
              new LoginService.Identity(
                  issuer,
                  user.getSubject(),
                  user.getEmail(),
                  Boolean.TRUE.equals(user.getEmailVerified()),
                  idps.idpKey(issuer, user.getClaims()),
                  user.getAuthenticatedAt()));
    } catch (DataAccessException | TransactionException e) {
      LOG.warn("Sign-in could not be completed (correlationId={})", CorrelationId.current(), e);
      invalidate(request);
      problems.write(response, HttpStatus.UNAUTHORIZED, "LOGIN_FAILED", "Sign-in failed");
      return;
    }
    if (result instanceof LoginService.Admitted admitted) {
      sessions.rotate(admitted.authentication(), request, response);
      response.sendRedirect(portalUrl);
    } else {
      deny(request, response);
    }
  }

  @Override
  public void onAuthenticationFailure(
      HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
      throws IOException {
    String code =
        exception instanceof OAuth2AuthenticationException oauth
            ? oauth.getError().getErrorCode()
            : "authentication_failed";
    // Failures before a pending login request matched (no state, no binding cookie, replay) are
    // anonymous noise: logged, never written to the insert-only audit table.
    if (UNMATCHED_REQUEST.contains(code)) {
      LOG.info("Sign-in callback without a matching login request (code={})", code);
    } else {
      audit.recordPlatform(
          "login",
          AuditOutcome.FAILURE,
          Map.of("reason", AUDITED_REASONS.contains(code) ? code : "other"));
    }
    invalidate(request);
    problems.write(response, HttpStatus.UNAUTHORIZED, "LOGIN_FAILED", "Sign-in failed");
  }

  private void deny(HttpServletRequest request, HttpServletResponse response) throws IOException {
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
