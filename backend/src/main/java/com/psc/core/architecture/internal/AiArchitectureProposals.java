package com.psc.core.architecture.internal;

import com.psc.core.architecture.ArchitectureProposals;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link ArchitectureProposals} as unconfirmed versions. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class AiArchitectureProposals implements ArchitectureProposals {

  private final ArchitectureService service;

  AiArchitectureProposals(ArchitectureService service) {
    this.service = service;
  }

  @Override
  public UUID propose(UUID runId, Proposal proposal) {
    return service.propose(runId, proposal);
  }
}
