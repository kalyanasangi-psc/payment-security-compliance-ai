package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository.MembershipRef;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Builds the {@link TenantContext} for each request from the server-side session (ADR-0008).
 *
 * <p>The membership is re-read on every request, so revoked or expired memberships and suspended
 * tenants take effect immediately. Sessions past the absolute lifetime are invalidated. Nothing
 * from the request (parameters, headers, body) contributes to the tenant.
 */
class TenantContextFilter extends OncePerRequestFilter {

  private final IdentityRepository identities;
  private final TransactionTemplate transactions;
  private final Clock clock;
  private final Duration absoluteLifetime;

  TenantContextFilter(
      IdentityRepository identities,
      TransactionTemplate transactions,
      Clock clock,
      Duration absoluteLifetime) {
    this.identities = identities;
    this.transactions = transactions;
    this.clock = clock;
    this.absoluteLifetime = absoluteLifetime;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication instanceof PscAuthentication psc) {
      Optional<TenantContext> context = resolve(psc);
      if (context.isPresent()) {
        TenantContextHolder.bind(context.get());
      } else {
        endSession(request);
      }
    } else if (authentication instanceof OperatorAuthentication) {
      // An operator session presented on the customer listener: anonymous here, but the
      // operator's session is left intact (review 1.3c L3).
      SecurityContextHolder.clearContext();
    } else if (authentication != null
        && !(authentication instanceof AnonymousAuthenticationToken)) {
      // Only PscAuthentication is a valid session principal; anything else (for example an
      // OIDC token left by an interrupted sign-in) ends the session.
      endSession(request);
    }
    try {
      chain.doFilter(request, response);
    } finally {
      TenantContextHolder.clear();
    }
  }

  private static void endSession(HttpServletRequest request) {
    SecurityContextHolder.clearContext();
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.invalidate();
    }
  }

  private Optional<TenantContext> resolve(PscAuthentication psc) {
    if (psc.authenticatedAt().plus(absoluteLifetime).isBefore(clock.instant())) {
      return Optional.empty();
    }
    Optional<MembershipRef> membership =
        TenantContextHolder.callInTenant(
            psc.tenantId(),
            () ->
                transactions.execute(
                    s -> identities.activeMembership(psc.membershipId(), psc.userId())));
    if (membership == null) {
      return Optional.empty();
    }
    return membership.filter(m -> m.tenantId().equals(psc.tenantId())).map(m -> contextOf(psc, m));
  }

  static TenantContext contextOf(PscAuthentication psc, MembershipRef membership) {
    Set<Role> roles =
        membership.roles().stream()
            .map(Role::fromCode)
            .flatMap(Optional::stream)
            .collect(Collectors.toUnmodifiableSet());
    return new TenantContext(
        psc.tenantId(),
        Optional.of(psc.userId()),
        Optional.of(psc.membershipId()),
        roles,
        membership.tenantWide(),
        membership.productIds(),
        membership.assessmentIds());
  }
}
