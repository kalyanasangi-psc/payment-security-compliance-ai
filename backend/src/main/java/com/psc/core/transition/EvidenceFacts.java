package com.psc.core.transition;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Port: evidence for a requirement, implemented by the evidence module (increment 1.5b). Until
 * extraction exists (1.6) the basis carries no procedure types and no facts, so sufficiency guards
 * G2/G3 keep failing closed.
 */
public interface EvidenceFacts {

  /**
   * The evidence basis of a requirement.
   *
   * @param facts the {@code evidence} fact namespace for sufficiency rules
   * @param maxTrustLevel highest trust level among validated items (for example {@code
   *     T3_automated_scanner})
   * @param procedureTypes procedure types the evidence covers
   * @param declarationOnly true when only customer declarations support the requirement
   * @param aiOnly true when only AI interpretation supports the requirement (T0)
   * @param evidenceIds validated evidence items
   * @param contributors users who uploaded or collected any of the items (SoD, G15)
   */
  record EvidenceBasis(
      JsonNode facts,
      String maxTrustLevel,
      Set<String> procedureTypes,
      boolean declarationOnly,
      boolean aiOnly,
      Set<UUID> evidenceIds,
      Set<UUID> contributors) {

    public EvidenceBasis {
      procedureTypes = Set.copyOf(procedureTypes);
      evidenceIds = Set.copyOf(evidenceIds);
      contributors = Set.copyOf(contributors);
    }
  }

  Optional<EvidenceBasis> basis(UUID versionId, String requirementId);
}
