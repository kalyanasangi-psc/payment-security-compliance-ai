package com.psc.core.identityaccess.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.listener.PipelineListener;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.shared.security.AgentToolAuthz;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.PipelineAuthz;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Independent authorization for every controller method (FR-IAM-02/05, OpenAPI {@code x-authz}).
 * Fails closed: platform handlers without {@link Authz}, or with an unknown action, are denied.
 * Object-level (ABAC) checks happen in the handlers and return 404 outside scope. Internal pipeline
 * handlers ({@link PipelineAuthz}) and the agent tool handler ({@link AgentToolAuthz}) are the two
 * carve-outs: they run only on their own listener and are authorized by the caller's certificate
 * identity (and, for tools, a verified OBO token) instead of an {@code x-authz} action.
 */
@Component
class AuthorizationInterceptor implements HandlerInterceptor {

  static final String STEP_UP_HEADER = "X-Step-Up-Assertion";

  private final AuditLog audit;
  private final com.psc.core.identityaccess.internal.listener.AdminListener adminListener;
  private final PipelineListener pipelineListener;
  private final ToolListener toolListener;

  AuthorizationInterceptor(
      AuditLog audit,
      com.psc.core.identityaccess.internal.listener.AdminListener adminListener,
      PipelineListener pipelineListener,
      ToolListener toolListener) {
    this.audit = audit;
    this.adminListener = adminListener;
    this.pipelineListener = pipelineListener;
    this.toolListener = toolListener;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (!(handler instanceof HandlerMethod method)
        || !method.getBeanType().getPackageName().startsWith("com.psc.core")) {
      // The internal listeners serve only their own handlers (review 1.5c L5).
      if (pipelineListener.isPipeline(request) || toolListener.isTool(request)) {
        throw ApiException.notFound();
      }
      return true;
    }
    Authz authz = method.getMethodAnnotation(Authz.class);
    PipelineAuthz pipelineAuthz = method.getMethodAnnotation(PipelineAuthz.class);
    AgentToolAuthz toolAuthz = method.getMethodAnnotation(AgentToolAuthz.class);
    // Internal agent tools (1.6a): only on the tool listener, with a verified OBO call.
    if (toolAuthz != null || toolListener.isTool(request)) {
      if (toolAuthz == null
          || authz != null
          || pipelineAuthz != null
          || !toolListener.isTool(request)) {
        throw ApiException.notFound();
      }
      if (ToolListener.call(request).isEmpty()) {
        throw ApiException.unauthorized();
      }
      return true;
    }
    // Internal pipeline operations (1.5c): only on the pipeline listener, by certificate identity.
    if (pipelineAuthz != null || pipelineListener.isPipeline(request)) {
      checkPipeline(authz, pipelineAuthz, request);
      return true;
    }
    Optional<Action> action = authz == null ? Optional.empty() : Action.byOperation(authz.value());
    if (action.isEmpty()) {
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    // An action exists only on its own listener (ADR-0034 §1); elsewhere it is not found.
    if (action.get().admin() != adminListener.isAdmin(request)) {
      throw ApiException.notFound();
    }
    if (action.get().access() == Action.Access.OPERATOR) {
      checkOperator(action.get(), request.getHeader(STEP_UP_HEADER));
    } else {
      check(action.get(), request.getHeader(STEP_UP_HEADER));
    }
    return true;
  }

  /**
   * A pipeline operation needs the pipeline listener, no {@link Authz}, and a caller identity
   * listed in {@link PipelineAuthz#identities()}; any other handler is not found on the pipeline
   * listener.
   */
  private void checkPipeline(Authz authz, PipelineAuthz pipelineAuthz, HttpServletRequest request) {
    if (pipelineAuthz == null || authz != null || !pipelineListener.isPipeline(request)) {
      throw ApiException.notFound();
    }
    PipelineIdentity identity =
        PipelineListener.identity(request).orElseThrow(ApiException::unauthorized);
    if (!Arrays.asList(pipelineAuthz.identities()).contains(identity)) {
      Map<String, String> details = new HashMap<>();
      details.put("identity", identity.id());
      details.put("reason", "identity_not_permitted");
      uploadId(request).ifPresent(id -> details.put("uploadId", id));
      audit.recordPlatform(pipelineAuthz.value(), AuditOutcome.DENIED, details);
      throw ApiException.forbidden(
          "PIPELINE_IDENTITY_NOT_PERMITTED", "This identity may not report this stage");
    }
  }

  /** The {@code uploadId} path variable, only when it is a well-formed UUID. */
  private static Optional<String> uploadId(HttpServletRequest request) {
    if (request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)
            instanceof Map<?, ?> variables
        && variables.get("uploadId") instanceof String value) {
      try {
        return Optional.of(UUID.fromString(value).toString());
      } catch (IllegalArgumentException e) {
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  private void checkOperator(Action action, String stepUpHeader) {
    com.psc.core.shared.security.OperatorContext operator =
        com.psc.core.shared.security.OperatorContextHolder.current()
            .orElseThrow(ApiException::unauthorized);
    if (!operator.active() && !action.allowedWhilePending()) {
      audit.recordPlatform(
          action.operation(),
          AuditOutcome.DENIED,
          Map.of("operator", operator.operatorId().toString(), "reason", "not_active"));
      throw ApiException.forbidden("OPERATOR_NOT_ACTIVE", "The operator is not yet activated");
    }
    // Session housekeeping, enrolment and activation need no approved role (re-review N-M1).
    if (!action.allowedWhilePending() && !operator.hasAnyRole(action.operatorRoles())) {
      audit.recordPlatform(
          action.operation(),
          AuditOutcome.DENIED,
          Map.of("operator", operator.operatorId().toString(), "reason", "role"));
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    if (action.stepUp() && (stepUpHeader == null || stepUpHeader.isBlank())) {
      audit.recordPlatform(
          action.operation(),
          AuditOutcome.DENIED,
          Map.of("operator", operator.operatorId().toString(), "reason", "step_up_required"));
      throw stepUpRequired();
    }
  }

  private void check(Action action, String stepUpHeader) {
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
    if (context.limitedToAssessments() && !action.forSingleAssessments()) {
      refuse(action, "assessment_scope");
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    // Step-up operations need an assertion; the handler verifies it against the exact request
    // (StepUpVerifier, ADR-0032). Without one the request stops here.
    if (action.stepUp() && (stepUpHeader == null || stepUpHeader.isBlank())) {
      refuse(action, "step_up_required");
      throw stepUpRequired();
    }
  }

  private void refuse(Action action, String reason) {
    audit.recordIndependently(
        action.operation(), AuditOutcome.DENIED, null, null, Map.of("reason", reason));
  }

  /** Refusal used when an operation needs step-up and no assertion was presented. */
  static ApiException stepUpRequired() {
    return ApiException.forbidden(
        "STEP_UP_REQUIRED", "This operation requires step-up authentication");
  }
}
