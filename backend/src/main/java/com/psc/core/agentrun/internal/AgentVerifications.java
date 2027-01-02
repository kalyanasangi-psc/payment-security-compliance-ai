package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.transition.Verifications;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link Verifications} for the transition guards. Run initiators (G15) are the initiators of runs
 * that proposed or escalated anything about the requirement and of verification runs bound to it. A
 * second opinion of the AI is no confirmation in the sense of G5 (ADR-0025 amendment 5).
 */
@Component
class AgentVerifications implements Verifications {

  private final AgentRunStore store;

  AgentVerifications(AgentRunStore store) {
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> runInitiators(UUID versionId, String requirementId) {
    return store.initiators(versionId, requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<String> opinion(UUID versionId, String requirementId) {
    return store.opinion(versionId, requirementId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean withoutOpinion(UUID versionId, String requirementId, OffsetDateTime proposedAt) {
    return store
        .opinion(versionId, requirementId, proposedAt)
        .filter(o -> !"insufficient".equals(o))
        .isEmpty();
  }
}
