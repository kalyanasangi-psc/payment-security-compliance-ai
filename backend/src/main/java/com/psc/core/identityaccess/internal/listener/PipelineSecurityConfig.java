package com.psc.core.identityaccess.internal.listener;

import com.psc.core.shared.security.PipelineIdentity;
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
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Security for the pipeline listener (INTERNAL_PIPELINE_CONTRACT.md): stateless, no cookies, no
 * session and no CSRF (callers are services authenticated by mutual TLS, never browsers). Every
 * request needs a verified client certificate whose subject maps to a pipeline identity; otherwise
 * it is refused and audited. Identity-to-operation is checked independently by the authorization
 * interceptor ({@code PipelineAuthz}). Selected by port; ordered before the admin and customer
 * chains.
 */
@Configuration
class PipelineSecurityConfig {

  /** Request bodies are small JSON reports; anything larger is refused before parsing. */
  static final long MAX_BODY_BYTES = 64 * 1024;

  /** The report of an accepted file can carry the findings of scanner reports. */
  static final long MAX_ACCEPTED_BYTES = 1024 * 1024;

  private static final String CERTIFICATES = "jakarta.servlet.request.X509Certificate";

  /**
   * Status of a certificate refusal: 503 when the revocation list cannot be used (our outage, which
   * pipeline clients retry), 403 otherwise (1.7 L4).
   */
  static HttpStatus refusalStatus(String reason) {
    return CrlRevocation.UNKNOWN.equals(reason)
        ? HttpStatus.SERVICE_UNAVAILABLE
        : HttpStatus.FORBIDDEN;
  }

  /** Retry hint when the revocation list cannot be used (1.7 L4). */
  static final String RETRY_AFTER_SECONDS = "60";

  @Bean
  @Order(0)
  SecurityFilterChain pipelineFilterChain(
      HttpSecurity http, PipelineListener pipeline, ProblemWriter problems) {
    http.securityMatcher(pipeline::isPipeline)
        .authorizeHttpRequests(auth ->
            auth.dispatcherTypeMatchers(DispatcherType.ERROR)
                .permitAll()
                .requestMatchers(
                    HttpMethod.POST,
                    PipelineListener.INTERNAL + "evidence/uploads/*/*",
                    PipelineListener.INTERNAL + "evidence/cleanups/claim",
                    PipelineListener.INTERNAL + "collections/claim",
                    PipelineListener.INTERNAL + "collections/*/result",
                    PipelineListener.INTERNAL + "collections/*/checked",
                    PipelineListener.INTERNAL + "collections/*/failed",
                    PipelineListener.INTERNAL + "test-jobs/claim",
                    PipelineListener.INTERNAL + "test-jobs/withdrawn",
                    PipelineListener.INTERNAL + "test-jobs/*/alive",
                    PipelineListener.INTERNAL + "test-jobs/*/result",
                    PipelineListener.INTERNAL + "test-jobs/*/failed")
                .authenticated()
                .anyRequest()
                .denyAll())
        // Mutual TLS, no cookies and no browser callers: CSRF does not apply.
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
                        "PIPELINE_UNAUTHENTICATED",
                        "A verified pipeline client certificate is required"))
                .accessDeniedHandler((request, response, e) ->
                    problems.write(response, HttpStatus.FORBIDDEN, "FORBIDDEN", "Forbidden")))
        .httpBasic(basic -> basic.disable())
        .formLogin(form -> form.disable())
        .logout(logout -> logout.disable())
        .headers(headers ->
            headers.contentSecurityPolicy(
                csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'")))
        .addFilterAfter(
            new CertificateAuthentication(pipeline, problems), SecurityContextHolderFilter.class);
    return http.build();
  }

  /**
   * Maps the verified client certificate to a pipeline identity. The chain was verified against the
   * pipeline trust store in the TLS handshake; here the request is refused (and audited) when no
   * certificate was presented, when the leaf is outside its validity period, or when its subject is
   * not one of the configured identities.
   */
  static final class CertificateAuthentication extends OncePerRequestFilter {

    private final PipelineListener pipeline;
    private final ProblemWriter problems;

    CertificateAuthentication(PipelineListener pipeline, ProblemWriter problems) {
      this.pipeline = pipeline;
      this.problems = problems;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      Object attribute = request.getAttribute(CERTIFICATES);
      if (!request.isSecure()
          || !(attribute instanceof X509Certificate[] certificates)
          || certificates.length == 0) {
        refuse(request, response, HttpStatus.UNAUTHORIZED, "no_client_certificate", Map.of());
        return;
      }
      X509Certificate leaf = certificates[0];
      Map<String, String> who = pipeline.certificateDetails(leaf);
      try {
        leaf.checkValidity();
      } catch (CertificateException e) {
        refuse(request, response, HttpStatus.UNAUTHORIZED, "certificate_not_valid_now", who);
        return;
      }
      Optional<String> problem = pipeline.leafProblem(leaf);
      if (problem.isPresent()) {
        // A CRL that is no longer usable is our outage, not the caller's fault: 503, retried.
        refuse(request, response, refusalStatus(problem.get()), problem.get(), who);
        return;
      }
      Optional<PipelineIdentity> identity = pipeline.identityOf(leaf);
      if (identity.isEmpty()) {
        refuse(request, response, HttpStatus.FORBIDDEN, "unknown_subject", who);
        return;
      }
      long length = request.getContentLengthLong();
      boolean accepted =
          identity.get() == PipelineIdentity.DLP && request.getRequestURI().endsWith("/accepted");
      if (length > (accepted ? MAX_ACCEPTED_BYTES : MAX_BODY_BYTES)) {
        problems.write(
            response, HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Request body too large");
        return;
      }
      if (length < 0 && "POST".equals(request.getMethod())) {
        problems.write(
            response, HttpStatus.LENGTH_REQUIRED, "LENGTH_REQUIRED", "Content-Length is required");
        return;
      }
      PipelineListener.bindIdentity(request, identity.get());
      SecurityContextHolder.getContext()
          .setAuthentication(
              new PreAuthenticatedAuthenticationToken(
                  identity.get().id(),
                  "N/A",
                  List.of(new SimpleGrantedAuthority("PIPELINE_" + identity.get().name()))));
      chain.doFilter(request, response);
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
      pipeline.refusals().refuse(reason, details);
      if (status == HttpStatus.SERVICE_UNAVAILABLE) {
        response.setHeader("Retry-After", RETRY_AFTER_SECONDS);
        problems.write(
            response,
            status,
            "REVOCATION_STATUS_UNAVAILABLE",
            "Certificate revocation status is unavailable; retry later");
        return;
      }
      problems.write(
          response,
          status,
          status == HttpStatus.UNAUTHORIZED ? "PIPELINE_UNAUTHENTICATED" : "PIPELINE_FORBIDDEN",
          status == HttpStatus.UNAUTHORIZED
              ? "A verified pipeline client certificate is required"
              : "This certificate is not a pipeline identity");
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
      return true;
    }
  }
}
