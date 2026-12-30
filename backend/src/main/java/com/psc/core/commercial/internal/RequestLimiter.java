package com.psc.core.commercial.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.internal.persistence.QuotaStore;
import com.psc.core.commercial.internal.persistence.QuotaStore.Counted;
import com.psc.core.commercial.internal.persistence.QuotaStore.RequestLimits;
import com.psc.core.commercial.internal.persistence.QuotaStore.Requests;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.LocalTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Requests per minute of signed-in people, per person and per company (ADR-0026 §2). It runs after
 * the authorization of the request. The internal listeners have no {@link Authz} and are not
 * counted.
 */
@Component
class RequestLimiter implements HandlerInterceptor {

  /** Stopping security tests must always work (ADR-0022). */
  private static final Set<String> NEVER_REFUSED =
      Set.of("revokeTestAuthorization", "emergencyStopTenantTesting");

  private final QuotaStore store;
  private final Limits limits;
  private final AuditLog audit;
  private final Clock clock;

  RequestLimiter(QuotaStore store, Limits limits, AuditLog audit, Clock clock) {
    this.store = store;
    this.limits = limits;
    this.audit = audit;
    this.clock = clock;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    Optional<UUID> user = TenantContextHolder.current().flatMap(TenantContext::userId);
    if (user.isEmpty() || !(handler instanceof HandlerMethod method)) {
      return true;
    }
    Authz authz = method.getMethodAnnotation(Authz.class);
    if (authz == null || NEVER_REFUSED.contains(authz.value())) {
      return true;
    }
    Counted both = store.countRequest(user.get());
    Requests counted = both.requests();
    RequestLimits limit = limits.requests(both.limits());
    boolean person = counted.person() > limit.person();
    if (!person && counted.company() <= limit.company()) {
      return true;
    }
    // Once a minute: the audit trail must not grow with every refused request.
    if (counted.person() == limit.person() + 1 || counted.company() == limit.company() + 1) {
      audit.recordIndependently(
          "limitRequests",
          AuditOutcome.DENIED,
          QuotaService.SUBJECT,
          "requests",
          Map.of("of", person ? "person" : "company"));
    }
    throw new ApiException(
            HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", "Too many requests in this minute")
        .withProperty("retryAfterSeconds", 60L - LocalTime.now(clock).getSecond());
  }
}
