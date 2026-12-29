package com.psc.core.commercial.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Records a refused quota when the request is done. While it is refused, the request holds the
 * counter's lock and a connection; asking for a second one then lets a few refusals at the same
 * moment take every connection and wait for each other.
 */
@Component
class RefusalAudit implements HandlerInterceptor {

  private record Refusal(String quota, Map<String, String> details) {}

  private static final String NAME = RefusalAudit.class.getName();

  private final AuditLog audit;

  RefusalAudit(AuditLog audit) {
    this.audit = audit;
  }

  void refused(String quota, Map<String, String> details) {
    Refusal refusal = new Refusal(quota, details);
    RequestAttributes request = RequestContextHolder.getRequestAttributes();
    if (request == null) {
      record(refusal);
    } else {
      request.setAttribute(NAME, refusal, RequestAttributes.SCOPE_REQUEST);
    }
  }

  /** The transaction is over and the caller's company is still known. */
  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception e) {
    if (request.getAttribute(NAME) instanceof Refusal refusal) {
      request.removeAttribute(NAME);
      record(refusal);
    }
  }

  private void record(Refusal refusal) {
    audit.recordIndependently(
        "requireQuota",
        AuditOutcome.DENIED,
        QuotaService.SUBJECT,
        refusal.quota(),
        refusal.details());
  }
}
