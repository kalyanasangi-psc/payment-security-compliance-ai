package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.transition.Verifications;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link Verifications} for the transition guards. Run initiators (G15) are the initiators of runs
 * that proposed or escalated anything about the requirement and of verification runs bound to it.
 * Verification records still fail closed: an AI verification result is recorded but does not yet
 * satisfy G5 on its own (whether it may is a decision for the ADR-0018 amendment; see 1.6a notes).
 */
@Component
class AgentVerifications implements Verifications {

  private final AgentRunStore store;

  AgentVerifications(AgentRunStore store) {
    this.store = store;
  }

  @Override
  public Optional<UUID> verificationFor(UUID versionId, String requirementId) {
    return Optional.empty();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> runInitiators(UUID versionId, String requirementId) {
    return store.initiators(versionId, requirementId);
  }
}
