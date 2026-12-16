package com.psc.core.identityaccess.internal.listener;

import com.psc.core.identityaccess.OboCall;
import com.psc.core.identityaccess.internal.Action;
import com.psc.core.identityaccess.internal.obo.OboValidator;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MembershipRef;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Security for the internal tool listener (INTERNAL_TOOL_CONTRACTS.md, ADR-0018 rev 3, ADR-0028
 * §3): stateless, no cookies, no session, no CSRF. A call needs, in order: a verified client
 * certificate issued directly by the internal CA with the exact AI service subject; an OBO token
 * ({@code Authorization: Bearer}) that {@link OboValidator} accepts; a token bound to that very
 * certificate ({@code cnf.x5t#S256}); an {@code X-Run-Thread-Id} equal to the token's thread; and
 * an initiating principal whose membership is still active, still covers the token's products and
 * still holds a role that may run AI work. Only then is a tenant context bound, with the tenant
 * taken from the verified token alone, no roles, and the token's product scope. Every refusal is
 * audited (bounded), with a reason and a certificate fingerprint, never token content. Run state,
 * tool permission and limits are checked by the agent-run module.
 */
@Configuration
class ToolSecurityConfig {

  /**
   * Status of a certificate refusal: 503 when the revocation list cannot be used (our outage, which
   * the AI service retries), 401 otherwise (1.7 L4).
   */
  static HttpStatus refusalStatus(String reason) {
    return CrlRevocation.UNKNOWN.equals(reason)
        ? HttpStatus.SERVICE_UNAVAILABLE
        : HttpStatus.UNAUTHORIZED;
  }

  /** Tool inputs are small JSON documents (INTERNAL_TOOL_CONTRACTS §1). */
  static final long MAX_BODY_BYTES = 64 * 1024;

  static final String THREAD_HEADER = "X-Run-Thread-Id";

  private static final String CERTIFICATES = "jakarta.servlet.request.X509Certificate";
  private static final Pattern BEARER = Pattern.compile("^Bearer ([A-Za-z0-9._-]{1,8192})$");

  @Bean
  @Order(0)
  SecurityFilterChain toolFilterChain(
      HttpSecurity http,
      ToolListener tools,
      ProblemWriter problems,
      OboValidator validator,
      IdentityRepository identities,
      TransactionTemplate transactions) {
    http.securityMatcher(tools::isTool)
        .authorizeHttpRequests(auth ->
            auth.dispatcherTypeMatchers(DispatcherType.ERROR)
                .permitAll()
                .requestMatchers(HttpMethod.POST, ToolListener.TOOLS + "*")
                .authenticated()
                .anyRequest()
                .denyAll())
        // Mutual TLS and bearer tokens, no cookies and no browser callers: CSRF does not apply.
        .csrf(csrf -> csrf.disable())
        .sessionManagement(
            sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .requestCache(cache -> cache.requestCache(new NullRequestCache()))
        .exceptionHandling(errors ->
            errors
                .authenticationEntryPoint((request, response, e) ->
                    problems.write(
                        response,
                        HttpStatus.UNAUTHORIZED,
                        "UNAUTHENTICATED",
                        "A verified AI service certificate and OBO token are required"))
                .accessDeniedHandler((request, response, e) ->
                    problems.write(response, HttpStatus.NOT_FOUND, "NOT_FOUND", "Not found")))
        .httpBasic(basic -> basic.disable())
        .formLogin(form -> form.disable())
        .logout(logout -> logout.disable())
        .headers(headers ->
            headers.contentSecurityPolicy(
                csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'")))
        .addFilterAfter(
            new ToolAuthentication(tools, problems, validator, identities, transactions),
            SecurityContextHolderFilter.class);
    return http.build();
  }

  /** Certificate, token, binding, thread and membership checks; binds the tenant context. */
  static final class ToolAuthentication extends OncePerRequestFilter {

    private final ToolListener tools;
    private final ProblemWriter problems;
    private final OboValidator validator;
    private final IdentityRepository identities;
    private final TransactionTemplate transactions;

    ToolAuthentication(
        ToolListener tools,
        ProblemWriter problems,
        OboValidator validator,
        IdentityRepository identities,
        TransactionTemplate transactions) {
      this.tools = tools;
      this.problems = problems;
      this.validator = validator;
      this.identities = identities;
      this.transactions = transactions;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      Object attribute = request.getAttribute(CERTIFICATES);
      if (!request.isSecure()
          || !(attribute instanceof X509Certificate[] certificates)
          || certificates.length == 0) {
        refuse(request, response, "no_client_certificate", Map.of());
        return;
      }
      X509Certificate leaf = certificates[0];
      Map<String, String> who = tools.certificateDetails(leaf);
      try {
        leaf.checkValidity();
      } catch (CertificateException e) {
        refuse(request, response, "certificate_not_valid_now", who);
        return;
      }
      Optional<String> problem = tools.leafProblem(leaf);
      if (problem.isPresent()) {
        // A CRL that is no longer usable is our outage, not the caller's fault: 503, retried.
        refuse(request, response, refusalStatus(problem.get()), problem.get(), who);
        return;
      }
      if (!tools.isAiService(leaf)) {
        refuse(request, response, "unknown_subject", who);
        return;
      }
      String authorization = request.getHeader("Authorization");
      java.util.regex.Matcher bearer = authorization == null ? null : BEARER.matcher(authorization);
      if (bearer == null || !bearer.matches()) {
        refuse(request, response, "no_token", who);
        return;
      }
      OboValidator.Result result = validator.verify(bearer.group(1));
      if (result.call().isEmpty()) {
        refuse(request, response, "token_" + result.reason(), who);
        return;
      }
      OboCall call = result.call().get();
      Map<String, String> known = new HashMap<>(who);
      known.put("jti", call.jti());
      known.put("threadId", call.threadId().toString());
      // RFC 8705: the token is usable only with the certificate it was issued for.
      if (!ToolListener.thumbprint(leaf).equals(call.certificateThumbprint())) {
        refuse(request, response, "certificate_binding_mismatch", known);
        return;
      }
      if (!call.threadId().toString().equals(request.getHeader(THREAD_HEADER))) {
        refuse(request, response, "thread_mismatch", known);
        return;
      }
      Optional<MembershipRef> membership = activeMembership(call);
      if (membership.isEmpty() || !covers(membership.get(), call)) {
        refuse(request, response, "membership_not_active", known);
        return;
      }
      // The initiator must still hold a role that may run AI work (security review 1.6a L1).
      if (!mayRunAgents(membership.get())) {
        refuse(request, response, "role_not_permitted", known);
        return;
      }
      long length = request.getContentLengthLong();
      if (length > MAX_BODY_BYTES) {
        refuse(request, response, HttpStatus.CONTENT_TOO_LARGE, "payload_too_large", known);
        return;
      }
      if (length < 0) {
        refuse(request, response, HttpStatus.LENGTH_REQUIRED, "length_required", known);
        return;
      }
      ToolListener.bindCall(request, call);
      SecurityContextHolder.getContext()
          .setAuthentication(
              new PreAuthenticatedAuthenticationToken(
                  "agent:" + call.userId(),
                  "N/A",
                  List.of(new SimpleGrantedAuthority("AI_ORCHESTRATOR"))));
      // The tenant comes only from the verified token; no roles: tools authorize by token scope.
      TenantContextHolder.bind(
          new TenantContext(
              call.tenantId(),
              Optional.of(call.userId()),
              Optional.of(call.membershipId()),
              Set.of(),
              false,
              call.productScope()));
      try {
        chain.doFilter(request, response);
      } finally {
        TenantContextHolder.clear();
      }
    }

    /** The initiating principal's membership, if still active in the token's (active) tenant. */
    private Optional<MembershipRef> activeMembership(OboCall call) {
      Optional<MembershipRef> membership =
          TenantContextHolder.callInTenant(
              call.tenantId(),
              () ->
                  transactions.execute(
                      s -> identities.activeMembership(call.membershipId(), call.userId())));
      if (membership == null) {
        return Optional.empty();
      }
      return membership.filter(m -> m.tenantId().equals(call.tenantId()));
    }

    /** The membership still covers every product the token names (revocation is immediate). */
    private static boolean covers(MembershipRef membership, OboCall call) {
      return membership.tenantWide() || membership.productIds().containsAll(call.productScope());
    }

    private static boolean mayRunAgents(MembershipRef membership) {
      Set<Role> allowed = Action.START_AGENT_RUN.roles();
      return membership.roles().stream()
          .map(Role::fromCode)
          .flatMap(Optional::stream)
          .anyMatch(allowed::contains);
    }

    private void refuse(
        HttpServletRequest request,
        HttpServletResponse response,
        String reason,
        Map<String, String> who)
        throws IOException {
      refuse(request, response, HttpStatus.UNAUTHORIZED, reason, who);
    }

    /** Refuses and audits, bounded per window (anyone reaching the port can cause these). */
    private void refuse(
        HttpServletRequest request,
        HttpServletResponse response,
        HttpStatus status,
        String reason,
        Map<String, String> who)
        throws IOException {
      Map<String, String> details = new HashMap<>(who);
      details.put("remote", MutualTls.clip(String.valueOf(request.getRemoteAddr())));
      tools.refusals().refuse(reason, details);
      switch (status) {
        case CONTENT_TOO_LARGE ->
            problems.write(response, status, "PAYLOAD_TOO_LARGE", "Request body too large");
        case LENGTH_REQUIRED ->
            problems.write(response, status, "LENGTH_REQUIRED", "Content-Length is required");
        case SERVICE_UNAVAILABLE -> {
          response.setHeader("Retry-After", PipelineSecurityConfig.RETRY_AFTER_SECONDS);
          problems.write(
              response,
              status,
              "REVOCATION_STATUS_UNAVAILABLE",
              "Certificate revocation status is unavailable; retry later");
        }
        default ->
            problems.write(
                response,
                HttpStatus.UNAUTHORIZED,
                "UNAUTHENTICATED",
                "A verified AI service certificate and OBO token are required");
      }
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
      return true;
    }
  }
}
