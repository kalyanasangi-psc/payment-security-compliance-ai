package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.evidence.internal.persistence.EvidenceStore.Support;
import com.psc.core.transition.EvidenceFacts;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link EvidenceFacts} from accepted evidence mapped to the requirement on the assessment version
 * (tenant-scoped by RLS). Uploads are {@code T2_manual_upload}, neither declarations nor AI output.
 * There is no extraction until 1.6: procedure types are empty and the fact namespace is {@code {}},
 * so sufficiency rules and G3 still fail closed.
 */
@Component
class EvidenceFactsService implements EvidenceFacts {

  private final EvidenceStore store;
  private final JsonMapper json;

  EvidenceFactsService(EvidenceStore store, JsonMapper json) {
    this.store = store;
    this.json = json;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<EvidenceBasis> basis(UUID versionId, String requirementId) {
    List<Support> support = store.support(versionId, requirementId);
    if (support.isEmpty()) {
      return Optional.empty();
    }
    Set<UUID> evidenceIds = new HashSet<>();
    Set<UUID> contributors = new HashSet<>();
    String maxTrust = null;
    for (Support s : support) {
      // Contributors of every mapped version stay conflicted (SoD, G15).
      if (s.collectedBy() != null) {
        contributors.add(s.collectedBy());
      }
      if (!s.current()) {
        continue;
      }
      evidenceIds.add(s.evidenceId());
      if (maxTrust == null || TrustLevels.rank(s.trustLevel()) > TrustLevels.rank(maxTrust)) {
        maxTrust = s.trustLevel();
      }
    }
    // Contributors stay conflicted even when no mapped version is current (re-review item 3);
    // without current evidence the basis cites nothing and carries no trust level.
    return Optional.of(
        new EvidenceBasis(
            json.createObjectNode(), maxTrust, Set.of(), false, false, evidenceIds, contributors));
  }
}
