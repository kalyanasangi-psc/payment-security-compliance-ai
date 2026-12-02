package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.crypto.EnvelopeEncryptor;
import com.psc.core.identityaccess.internal.listener.AdminListener;
import com.psc.core.identityaccess.internal.persistence.LoginRequestStore;
import com.psc.core.shared.security.OperatorContextHolder;
import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Security for the admin listener (ADR-0034 §1–2): workforce OIDC sign-in (PKCE, BFF) under {@code
 * /api/v1/admin-auth}, the {@code __Host-psc-admin} session, CSRF, and operator context. Selected
 * by port; ordered before the customer chain.
 */
@Configuration
class AdminSecurityConfig {

  static final String LOGIN_PATH = AdminListener.ADMIN_AUTH + "login";
  static final String CALLBACK_PATH = AdminListener.ADMIN_AUTH + "callback";
  static final String LOGOUT_PATH = AdminListener.ADMIN_AUTH + "logout";
  static final String LOGIN_COOKIE = "__Host-psc-admin-login";
  static final String SESSION_COOKIE = "__Host-psc-admin";

  @Bean
  @Order(1)
  SecurityFilterChain adminFilterChain(
      HttpSecurity http,
      AdminListener admin,
      ClientRegistrationRepository registrations,
      LoginRequestStore loginStore,
      EnvelopeEncryptor encryptor,
      TransactionTemplate transactions,
      JsonMapper json,
      Clock clock,
      OperatorSignIn signIn,
      SecurityContextRepository contexts,
      CsrfTokenRepository csrfTokens,
      ProblemWriter problems,
      AuditLog audit,
      com.psc.core.identityaccess.internal.persistence.OperatorStore operatorStore,
      @Value("${psc.admin.session.absolute-lifetime:8h}") Duration absoluteLifetime,
      @Value("${psc.login.max-pending:10000}") int maxPendingLogins) {
    DatabaseLoginRequestRepository loginRequests =
        new DatabaseLoginRequestRepository(
            loginStore, encryptor, transactions, json, clock, LOGIN_COOKIE, "admin");
    http.securityMatcher(admin::isAdmin)
        .authorizeHttpRequests(auth ->
            auth.dispatcherTypeMatchers(DispatcherType.ERROR)
                .permitAll()
                .requestMatchers(LOGIN_PATH, CALLBACK_PATH)
                .permitAll()
                .requestMatchers(AdminListener.ADMIN_API + "**", AdminListener.ADMIN_AUTH + "**")
                .authenticated()
                .anyRequest()
                .denyAll())
        .oauth2Login(login ->
            login
                .loginPage(LOGIN_PATH)
                .authorizationEndpoint(endpoint ->
                    endpoint
                        .authorizationRequestResolver(resolver(registrations))
                        .authorizationRequestRepository(loginRequests))
                .redirectionEndpoint(endpoint -> endpoint.baseUri(CALLBACK_PATH))
                .authorizedClientRepository(new NoTokens())
                .successHandler(signIn)
                .failureHandler(signIn))
        .logout(logout ->
            logout
                .logoutUrl(LOGOUT_PATH)
                .addLogoutHandler((request, response, authentication) ->
                    OperatorContextHolder.current()
                        .ifPresent(o ->
                            audit.recordPlatform(
                                "adminLogout",
                                AuditOutcome.SUCCESS,
                                Map.of("operator", o.operatorId().toString()))))
                .logoutSuccessHandler(
                    new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT))
                .invalidateHttpSession(true)
                .clearAuthentication(true)
                .addLogoutHandler((request, response, authentication) ->
                    response.addHeader(
                        "Set-Cookie",
                        ResponseCookie.from(SESSION_COOKIE, "")
                            .httpOnly(true)
                            .secure(true)
                            .sameSite("Strict")
                            .path("/")
                            .maxAge(Duration.ZERO)
                            .build()
                            .toString())))
        .csrf(csrf ->
            csrf.csrfTokenRepository(csrfTokens)
                .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
        .securityContext(context -> context.securityContextRepository(contexts))
        .requestCache(cache -> cache.requestCache(new NullRequestCache()))
        .sessionManagement(sessions ->
            sessions
                .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                .sessionFixation(fixation -> fixation.changeSessionId()))
        .exceptionHandling(errors ->
            errors
                .authenticationEntryPoint((request, response, e) ->
                    problems.write(
                        response, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign-in required"))
                .accessDeniedHandler((request, response, e) ->
                    problems.write(
                        response, HttpStatus.FORBIDDEN, "CSRF_OR_ACCESS_DENIED", "Forbidden")))
        .httpBasic(basic -> basic.disable())
        .formLogin(form -> form.disable())
        .headers(headers ->
            headers.contentSecurityPolicy(
                csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'")))
        .addFilterAfter(
            new OperatorContextFilter(clock, absoluteLifetime, operatorStore),
            SecurityContextHolderFilter.class)
        .addFilterBefore(
            new LoginThrottle(
                loginStore, transactions, problems, maxPendingLogins, LOGIN_PATH, "admin"),
            OAuth2AuthorizationRequestRedirectFilter.class);
    return http.build();
  }

  /** Only the workforce registration starts here; {@code ?reauth=true} forces a fresh sign-in. */
  private static OAuth2AuthorizationRequestResolver resolver(
      ClientRegistrationRepository registrations) {
    DefaultOAuth2AuthorizationRequestResolver delegate =
        new DefaultOAuth2AuthorizationRequestResolver(registrations, LOGIN_PATH);
    delegate.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
    DefaultOAuth2AuthorizationRequestResolver reauth =
        new DefaultOAuth2AuthorizationRequestResolver(registrations, LOGIN_PATH);
    reauth.setAuthorizationRequestCustomizer(
        OAuth2AuthorizationRequestCustomizers.withPkce()
            .andThen(builder ->
                builder.additionalParameters(params -> {
                  params.put("max_age", "0");
                  params.put("prompt", "login");
                })));
    return new OAuth2AuthorizationRequestResolver() {
      @Override
      public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
        return LOGIN_PATH.equals(request.getRequestURI()) && "GET".equals(request.getMethod())
            ? ("true".equals(request.getParameter("reauth")) ? reauth : delegate)
                .resolve(request, OperatorSignIn.REGISTRATION_ID)
            : null;
      }

      @Override
      public OAuth2AuthorizationRequest resolve(
          HttpServletRequest request, String clientRegistrationId) {
        return null;
      }
    };
  }

  /** Workforce tokens are never kept: the session holds only the operator authentication. */
  private static final class NoTokens implements OAuth2AuthorizedClientRepository {
    @Override
    public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(
        String clientRegistrationId,
        org.springframework.security.core.Authentication principal,
        HttpServletRequest request) {
      return null;
    }

    @Override
    public void saveAuthorizedClient(
        OAuth2AuthorizedClient authorizedClient,
        org.springframework.security.core.Authentication principal,
        HttpServletRequest request,
        jakarta.servlet.http.HttpServletResponse response) {
      // Intentionally not stored (ADR-0034 §2).
    }

    @Override
    public void removeAuthorizedClient(
        String clientRegistrationId,
        org.springframework.security.core.Authentication principal,
        HttpServletRequest request,
        jakarta.servlet.http.HttpServletResponse response) {
      // Nothing stored.
    }
  }
}
