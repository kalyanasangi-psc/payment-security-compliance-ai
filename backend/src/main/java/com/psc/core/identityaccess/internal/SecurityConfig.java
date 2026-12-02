package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.LoginRequestStore;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * BFF session security (ADR-0028): OIDC authorization code with PKCE through Core, server-side
 * sessions in PostgreSQL, CSRF header on state-changing requests, problem+json errors. Everything
 * outside {@code /api/v1} and health is denied.
 */
@Configuration
class SecurityConfig {

  static final String LOGIN_PATH = "/api/v1/auth/login";
  static final String CALLBACK_PATH = "/api/v1/auth/callback";
  static final String LOGOUT_PATH = "/api/v1/auth/logout";
  static final String REGISTRATION_ID = "psc";
  static final String SESSION_COOKIE = "__Host-psc-session";

  @Bean
  SecurityContextRepository securityContextRepository() {
    return new HttpSessionSecurityContextRepository();
  }

  @Bean
  CsrfTokenRepository csrfTokenRepository() {
    HttpSessionCsrfTokenRepository repository = new HttpSessionCsrfTokenRepository();
    repository.setHeaderName("X-CSRF-Token");
    repository.setParameterName("_csrf_disabled");
    return repository;
  }

  @Bean
  @org.springframework.core.annotation.Order(2)
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      com.psc.core.identityaccess.internal.listener.AdminListener admin,
      ClientRegistrationRepository registrations,
      DatabaseLoginRequestRepository loginRequests,
      EncryptedSessionAuthorizedClientRepository authorizedClients,
      LoginHandlers loginHandlers,
      SecurityContextRepository contexts,
      CsrfTokenRepository csrfTokens,
      IdentityRepository identities,
      TransactionTemplate transactions,
      Clock clock,
      ProblemWriter problems,
      AuditLog audit,
      LoginRequestStore loginStore,
      @Value("${psc.session.absolute-lifetime:12h}") Duration absoluteLifetime,
      @Value("${psc.login.max-pending:10000}") int maxPendingLogins) {
    // Customer listener only; the admin listener has its own chain (ADR-0034 §1).
    http.securityMatcher(request -> !admin.isAdmin(request))
        .authorizeHttpRequests(auth ->
            auth.dispatcherTypeMatchers(DispatcherType.ERROR)
                .permitAll()
                .requestMatchers("/actuator/health", LOGIN_PATH, CALLBACK_PATH)
                .permitAll()
                .requestMatchers("/api/v1/**")
                .authenticated()
                .anyRequest()
                .denyAll())
        .oauth2Login(login ->
            login
                .loginPage(LOGIN_PATH)
                .authorizationEndpoint(endpoint ->
                    endpoint
                        .authorizationRequestResolver(loginResolver(registrations))
                        .authorizationRequestRepository(loginRequests))
                .redirectionEndpoint(endpoint -> endpoint.baseUri(CALLBACK_PATH))
                .authorizedClientRepository(authorizedClients)
                .successHandler(loginHandlers)
                .failureHandler(loginHandlers))
        .logout(logout ->
            logout
                .logoutUrl(LOGOUT_PATH)
                .addLogoutHandler(auditLogout(audit))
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
            new TenantContextFilter(identities, transactions, clock, absoluteLifetime),
            SecurityContextHolderFilter.class)
        .addFilterBefore(
            new LoginThrottle(
                loginStore, transactions, problems, maxPendingLogins, LOGIN_PATH, "customer"),
            OAuth2AuthorizationRequestRedirectFilter.class);
    return http.build();
  }

  /** {@code GET /api/v1/auth/login} starts the code flow with PKCE for the single registration. */
  private static OAuth2AuthorizationRequestResolver loginResolver(
      ClientRegistrationRepository registrations) {
    DefaultOAuth2AuthorizationRequestResolver delegate =
        new DefaultOAuth2AuthorizationRequestResolver(registrations, LOGIN_PATH);
    delegate.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
    // ?reauth=true forces a real authentication at the IdP (max_age=0, prompt=login); its
    // auth_time then makes the session fresh enough to register a first key (ADR-0032 §6).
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
                .resolve(request, REGISTRATION_ID)
            : null;
      }

      @Override
      public OAuth2AuthorizationRequest resolve(
          HttpServletRequest request, String clientRegistrationId) {
        return null;
      }
    };
  }

  private static LogoutHandler auditLogout(AuditLog audit) {
    return (request, response, authentication) ->
        TenantContextHolder.current()
            .ifPresent(context ->
                audit.recordIndependently(
                    "logout",
                    AuditOutcome.SUCCESS,
                    "user",
                    context.userId().map(Object::toString).orElse(null),
                    Map.of()));
  }
}
