package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.persistence.OperatorStore;
import com.psc.core.shared.security.OperatorContext;
import com.psc.core.shared.security.OperatorContextHolder;
import com.psc.core.shared.security.OperatorRole;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Binds the {@link OperatorContext} on the admin listener from the admin session (ADR-0034 §3).
 * Sessions past the operator absolute lifetime (8 hours) end. The operator's status is read from
 * the database on every request: a disabled or unknown operator's session ends at once, and a
 * pending one is marked inactive (review 1.3c H1, L2). A tenant user's principal is anonymous here.
 */
class OperatorContextFilter extends OncePerRequestFilter {

  private final Clock clock;
  private final Duration absoluteLifetime;
  private final OperatorStore operators;

  OperatorContextFilter(Clock clock, Duration absoluteLifetime, OperatorStore operators) {
    this.clock = clock;
    this.absoluteLifetime = absoluteLifetime;
    this.operators = operators;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication instanceof OperatorAuthentication operator) {
      Optional<OperatorStore.State> state = operators.state(operator.operatorId());
      if (operator.authenticatedAt().plus(absoluteLifetime).isBefore(clock.instant())
          || state.isEmpty()
          || "disabled".equals(state.get().status())) {
        endSession(request);
      } else {
        Set<OperatorRole> idpRoles =
            operator.roles().stream()
                .map(OperatorRole::fromCode)
                .flatMap(Optional::stream)
                .collect(Collectors.toUnmodifiableSet());
        boolean active = "active".equals(state.get().status());
        // Effective roles: IdP groups intersected with the approved roles (re-review N-M1).
        Set<OperatorRole> effective =
            active
                ? idpRoles.stream()
                    .filter(r -> state.get().approvedRoles().contains(r.code()))
                    .collect(Collectors.toUnmodifiableSet())
                : Set.of(); // pending: no effective role (re-review 2, finding 6)
        OperatorContextHolder.bind(
            new OperatorContext(
                operator.operatorId(), effective, operator.identities(), active, idpRoles));
      }
    } else if (authentication instanceof PscAuthentication) {
      // A customer session presented on the admin listener: anonymous here, but the customer's
      // session is left intact (review 1.3c L3).
      SecurityContextHolder.clearContext();
    } else if (authentication != null
        && !(authentication instanceof AnonymousAuthenticationToken)) {
      endSession(request);
    }
    try {
      chain.doFilter(request, response);
    } finally {
      OperatorContextHolder.clear();
    }
  }

  private static void endSession(HttpServletRequest request) {
    SecurityContextHolder.clearContext();
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.invalidate();
    }
  }
}
