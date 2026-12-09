package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.persistence.LoginRequestStore;
import com.psc.core.shared.web.ProblemWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Cap on pending sign-in requests per listener: an anonymous login request creates a database row,
 * so above the cap new sign-ins on that listener get 429 until rows expire (the admin listener has
 * its own count, review 1.3c M8). Per-IP rate limits are applied at the edge (WAF, LLD §30); this
 * is the in-application backstop.
 */
class LoginThrottle extends OncePerRequestFilter {

  private final LoginRequestStore store;
  private final TransactionTemplate transactions;
  private final ProblemWriter problems;
  private final int cap;
  private final String loginPath;
  private final String listener;

  LoginThrottle(
      LoginRequestStore store,
      TransactionTemplate transactions,
      ProblemWriter problems,
      int cap,
      String loginPath,
      String listener) {
    this.loginPath = loginPath;
    this.listener = listener;
    this.store = store;
    this.transactions = transactions;
    this.problems = problems;
    this.cap = cap;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !loginPath.equals(request.getRequestURI());
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    Integer pending = transactions.execute(s -> store.pending(listener, cap));
    if (pending == null || pending >= cap) {
      problems.write(
          response, HttpStatus.TOO_MANY_REQUESTS, "LOGIN_THROTTLED", "Too many pending sign-ins");
      return;
    }
    chain.doFilter(request, response);
  }
}
