package com.psc.core.evidence.internal;

import com.psc.core.evidence.EvidenceRecords;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.shared.web.ApiException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;

/** {@link EvidenceRecords} over the record view of {@link EvidenceService}. */
@Component
class AgentEvidenceRecords implements EvidenceRecords {

  private final EvidenceStore store;
  private final EvidenceService evidence;

  AgentEvidenceRecords(EvidenceStore store, EvidenceService evidence) {
    this.store = store;
    this.evidence = evidence;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<ObjectNode> currentOf(UUID evidenceId, UUID assessmentId) {
    Optional<EvidenceStore.CurrentVersion> current = store.current(evidenceId);
    if (current.isEmpty() || !current.get().assessmentId().equals(assessmentId)) {
      return Optional.empty();
    }
    try {
      ObjectNode view = (ObjectNode) evidence.record(evidenceId);
      view.remove("tenantId");
      return Optional.of(view);
    } catch (ApiException e) {
      // Outside the bound product scope: absent.
      return Optional.empty();
    }
  }
}
