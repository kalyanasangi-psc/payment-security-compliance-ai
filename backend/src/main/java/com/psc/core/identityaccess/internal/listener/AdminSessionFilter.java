package com.psc.core.identityaccess.internal.listener;

import com.psc.core.identityaccess.internal.persistence.AdminSessionStore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.web.http.CookieHttpSessionIdResolver;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Admin-port requests get their sessions from the admin store (review 1.3c M1). This filter runs
 * just before Spring Session's own filter; on the admin port it applies a {@link
 * SessionRepositoryFilter} over the admin store with the {@code __Host-psc-admin} cookie, and
 * Spring Session's filter then skips the request (it is marked as filtered by class name). Other
 * ports are untouched, so customer sessions stay in the customer store.
 */
@Configuration(proxyBeanMethods = false)
class AdminSessionFilter {

  @Bean
  FilterRegistrationBean<OncePerRequestFilter> adminSessions(
      AdminListener admin, AdminSessionStore store) {
    SessionRepositoryFilter<?> sessions = new SessionRepositoryFilter<>(store.repository());
    CookieHttpSessionIdResolver resolver = new CookieHttpSessionIdResolver();
    resolver.setCookieSerializer(ListenerCookieSerializer.cookie(ListenerCookieSerializer.ADMIN));
    sessions.setHttpSessionIdResolver(resolver);
    OncePerRequestFilter filter =
        new OncePerRequestFilter() {
          @Override
          protected void doFilterInternal(
              HttpServletRequest request, HttpServletResponse response, FilterChain chain)
              throws ServletException, IOException {
            if (admin.isAdmin(request)) {
              sessions.doFilter(request, response, chain);
            } else {
              chain.doFilter(request, response);
            }
          }

          @Override
          protected boolean shouldNotFilterErrorDispatch() {
            return false;
          }
        };
    FilterRegistrationBean<OncePerRequestFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER - 1);
    registration.setDispatcherTypes(
        jakarta.servlet.DispatcherType.REQUEST,
        jakarta.servlet.DispatcherType.ERROR,
        jakarta.servlet.DispatcherType.ASYNC);
    return registration;
  }

  /**
   * Fail-closed check after both session filters (re-review N-L4): an admin-port request must be
   * served by the admin store and a customer-port request must not be. The customer filter skips
   * admin-port requests only through Spring Session's own "already filtered" marker; if that ever
   * changes, requests are refused instead of silently mixing stores.
   */
  @Bean
  FilterRegistrationBean<OncePerRequestFilter> sessionStoreCheck(
      AdminListener admin, AdminSessionStore store) {
    OncePerRequestFilter filter =
        new OncePerRequestFilter() {
          @Override
          protected void doFilterInternal(
              HttpServletRequest request, HttpServletResponse response, FilterChain chain)
              throws ServletException, IOException {
            boolean adminStore =
                request.getAttribute(SessionRepositoryFilter.SESSION_REPOSITORY_ATTR)
                    == store.repository();
            if (admin.isAdmin(request) != adminStore) {
              throw new IllegalStateException("session store does not match the listener");
            }
            chain.doFilter(request, response);
          }

          @Override
          protected boolean shouldNotFilterErrorDispatch() {
            return true;
          }
        };
    FilterRegistrationBean<OncePerRequestFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER + 1);
    return registration;
  }
}
