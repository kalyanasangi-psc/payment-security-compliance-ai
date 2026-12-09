package com.psc.core.transition.internal;

import com.psc.core.transition.AiProposals;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.Proposal;
import com.psc.core.transition.internal.guard.Source;
import com.psc.core.transition.internal.persistence.StatusStore;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link AiProposals} over the transition service with {@link Source#AI}. */
@Service
class AiProposalService implements AiProposals {

  private final TransitionService transitions;
  private final StatusStore store;

  AiProposalService(TransitionService transitions, StatusStore store) {
    this.transitions = transitions;
    this.store = store;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Outcome propose(
      String action,
      VersionContext version,
      String requirementId,
      Dimension dimension,
      String value,
      String rationale,
      List<UUID> evidenceIds,
      List<String> citedRequirements,
      UUID author) {
    if (!DIMENSIONS.contains(dimension)) {
      throw new IllegalArgumentException("not an AI-proposable dimension: " + dimension);
    }
    TransitionService.Outcome outcome =
        transitions.propose(
            action,
            version,
            requirementId,
            new Proposal(
                dimension,
                value,
                rationale,
                evidenceIds,
                Source.AI,
                author,
                citedRequirements,
                false),
            null,
            null);
    return new Outcome(
        outcome.verdict(), outcome.resultingValue(), outcome.reviewId(), outcome.violations());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean tracks(UUID versionId, String requirementId) {
    return store.read(versionId, requirementId).isPresent();
  }
}
