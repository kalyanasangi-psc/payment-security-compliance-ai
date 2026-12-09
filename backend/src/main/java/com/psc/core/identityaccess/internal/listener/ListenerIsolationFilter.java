package com.psc.core.identityaccess.internal.listener;

import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Listener isolation before any security filter (ADR-0034 §1, 1.5c): admin paths exist only on the
 * admin port, {@code /internal/tools/**} only on the tool port (1.6a), the other {@code
 * /internal/**} paths only on the pipeline port (and nothing else on either), and every other path
 * only on the customer port. Anything else is answered 404, so no listener reveals another's API.
 */
@Configuration(proxyBeanMethods = false)
class ListenerIsolationFilter {

  @Bean
  FilterRegistrationBean<OncePerRequestFilter> listenerIsolation(
      AdminListener admin, PipelineListener pipeline, ToolListener tools, ProblemWriter problems) {
    OncePerRequestFilter filter =
        new OncePerRequestFilter() {
          @Override
          protected void doFilterInternal(
              HttpServletRequest request, HttpServletResponse response, FilterChain chain)
              throws ServletException, IOException {
            // An error dispatch is judged by the request that failed, so a filter error on the
            // pipeline listener surfaces as a 5xx, not a 404 (review 1.5c L2).
            String uri =
                request.getDispatcherType() == DispatcherType.ERROR
                        && request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI)
                            instanceof String failed
                    ? failed
                    : request.getRequestURI();
            boolean toolPort = tools.isTool(request);
            boolean toolPath = ToolListener.isToolPath(uri);
            boolean pipelinePort = pipeline.isPipeline(request);
            boolean internalPath = PipelineListener.isInternalPath(uri) && !toolPath;
            boolean adminPort = admin.isAdmin(request);
            boolean adminPath = AdminListener.isAdminPath(uri);
            boolean internalPort = toolPort || pipelinePort;
            if (toolPort != toolPath
                || pipelinePort != internalPath
                || (!internalPort && adminPort != adminPath)) {
              problems.write(response, HttpStatus.NOT_FOUND, "NOT_FOUND", "Resource not found");
              return;
            }
            chain.doFilter(request, response);
          }

          @Override
          protected boolean shouldNotFilterErrorDispatch() {
            return false;
          }
        };
    FilterRegistrationBean<OncePerRequestFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ERROR);
    registration.setName("listenerIsolation");
    return registration;
  }
}
