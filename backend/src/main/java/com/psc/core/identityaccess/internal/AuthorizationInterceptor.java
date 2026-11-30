package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Independent authorization for every controller method (FR-IAM-02/05, OpenAPI {@code x-authz}).
 * Fails closed: platform handlers without {@link Authz}, or with an unknown action, are denied.
 * Object-level (ABAC) checks happen in the handlers and return 404 outside scope.
 */
@Component
class AuthorizationInterceptor implements HandlerInterceptor {

  private final AuditLog audit;

  AuthorizationInterceptor(AuditLog audit) {
    this.audit = audit;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (!(handler instanceof HandlerMethod method)
        || !method.getBeanType().getPackageName().startsWith("com.psc.core")) {
      return true;
    }
    Authz authz = method.getMethodAnnotation(Authz.class);
    Optional<Action> action = authz == null ? Optional.empty() : Action.byOperation(authz.value());
    if (action.isEmpty()) {
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    check(action.get());
    return true;
  }

  private void check(Action action) {
    if (action.access() == Action.Access.PUBLIC) {
      return;
    }
    TenantContext context =
        TenantContextHolder.current()
            .filter(c -> c.userId().isPresent())
            .orElseThrow(ApiException::unauthorized);
    if (action.access() == Action.Access.ROLES && !context.hasAnyRole(action.roles())) {
      refuse(action, "role");
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    if (action.stepUp()) {
      refuse(action, "step_up_required");
      throw stepUpRequired();
    }
  }

  private void refuse(Action action, String reason) {
    audit.recordIndependently(
        action.operation(), AuditOutcome.DENIED, null, null, Map.of("reason", reason));
  }

  /** WebAuthn step-up arrives in increment 1.2b; until then such operations fail closed. */
  static ApiException stepUpRequired() {
    return ApiException.forbidden(
        "STEP_UP_REQUIRED", "This operation requires step-up authentication");
  }
}
