package com.psc.core.identityaccess.internal.listener;

import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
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
 * Listener isolation before any security filter (ADR-0034 §1): admin paths exist only on the admin
 * port and every other path only on the customer port. Anything else is answered 404, so neither
 * listener reveals the other's API.
 */
@Configuration(proxyBeanMethods = false)
class ListenerIsolationFilter {

  @Bean
  FilterRegistrationBean<OncePerRequestFilter> listenerIsolation(
      AdminListener admin, ProblemWriter problems) {
    OncePerRequestFilter filter =
        new OncePerRequestFilter() {
          @Override
          protected void doFilterInternal(
              HttpServletRequest request, HttpServletResponse response, FilterChain chain)
              throws ServletException, IOException {
            boolean adminPort = admin.isAdmin(request);
            boolean adminPath = AdminListener.isAdminPath(request.getRequestURI());
            if (adminPort != adminPath) {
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
