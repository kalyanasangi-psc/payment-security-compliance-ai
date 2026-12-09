package com.psc.core.identityaccess.internal;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Component;

/** Session id and CSRF token rotation (login, refresh and tenant switch). */
@Component
class SessionSupport {

  private final SecurityContextRepository contexts;
  private final CsrfTokenRepository csrfTokens;

  SessionSupport(SecurityContextRepository contexts, CsrfTokenRepository csrfTokens) {
    this.contexts = contexts;
    this.csrfTokens = csrfTokens;
  }

  /** Stores the authentication, then issues a new session id and a new CSRF token. */
  void rotate(
      org.springframework.security.core.Authentication authentication,
      HttpServletRequest request,
      HttpServletResponse response) {
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(authentication);
    SecurityContextHolder.setContext(context);
    contexts.saveContext(context, request, response);
    request.changeSessionId();
    csrfTokens.saveToken(null, request, response);
    CsrfToken fresh = csrfTokens.generateToken(request);
    csrfTokens.saveToken(fresh, request, response);
    request.setAttribute(CsrfToken.class.getName(), fresh);
  }
}
