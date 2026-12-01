package com.psc.core.identityaccess.internal;

import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Component;

/**
 * Deletes server-side sessions when access is withdrawn (ADR-0028 §2): sessions are indexed by
 * principal name (the user id).
 */
@Component
public class SessionRevoker {

  private final FindByIndexNameSessionRepository<? extends Session> sessions;

  SessionRevoker(FindByIndexNameSessionRepository<? extends Session> sessions) {
    this.sessions = sessions;
  }

  /** Deletes every session of the user. */
  public int revokeAll(UUID userId) {
    return revoke(userId, null);
  }

  /** Deletes the user's sessions whose active membership is {@code membershipId}. */
  public int revokeForMembership(UUID userId, UUID membershipId) {
    return revoke(userId, membershipId);
  }

  private int revoke(UUID userId, UUID membershipId) {
    Map<String, ? extends Session> found = sessions.findByPrincipalName(userId.toString());
    int deleted = 0;
    for (Map.Entry<String, ? extends Session> entry : found.entrySet()) {
      if (membershipId == null
          || activeMembership(entry.getValue()) == null
          || membershipId.equals(activeMembership(entry.getValue()))) {
        sessions.deleteById(entry.getKey());
        deleted++;
      }
    }
    return deleted;
  }

  private static UUID activeMembership(Session session) {
    Object context =
        session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
    if (context instanceof SecurityContext security
        && security.getAuthentication() instanceof PscAuthentication psc) {
      return psc.membershipId();
    }
    return null;
  }
}
