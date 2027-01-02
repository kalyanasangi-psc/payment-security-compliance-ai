package com.psc.core.evidence.internal;

import com.psc.core.evidence.PlannedEvidence;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore;
import com.psc.core.evidence.internal.persistence.EvidencePlanStore.Entry;
import com.psc.core.evidence.internal.persistence.EvidenceRequestStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link PlannedEvidence} over the plan. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class PlannedEvidenceReader implements PlannedEvidence {

  /** More than any requirement has: the pack's schema allows 50 procedures. */
  private static final int ENTRIES = 1000;

  private final EvidencePlanStore plan;
  private final EvidenceRequestStore requests;

  PlannedEvidenceReader(EvidencePlanStore plan, EvidenceRequestStore requests) {
    this.plan = plan;
    this.requests = requests;
  }

  @Override
  public List<Planned> of(UUID versionId, String requirementId) {
    boolean received = requests.evidenced(versionId).contains(requirementId);
    Set<String> asked = requests.everAsked(versionId);
    Map<String, Planned> found = new LinkedHashMap<>();
    for (Entry e : plan.page(versionId, requirementId, "planned", null, null, null, ENTRIES)) {
      String id = e.planned().definitionId();
      if (id != null) {
        found.putIfAbsent(
            id,
            new Planned(
                id,
                e.planned().evidenceType(),
                e.planned().targetComponentTypes(),
                e.planned().methods(),
                received ? "received" : asked.contains(id) ? "requested" : "needed"));
      }
    }
    return List.copyOf(found.values());
  }
}
