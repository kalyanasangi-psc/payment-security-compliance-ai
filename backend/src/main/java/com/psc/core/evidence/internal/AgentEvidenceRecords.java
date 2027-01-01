package com.psc.core.evidence.internal;

import com.psc.core.evidence.EvidenceContent;
import com.psc.core.evidence.EvidenceRecords;
import com.psc.core.evidence.EvidenceTexts;
import com.psc.core.evidence.internal.persistence.EvidenceStore;
import com.psc.core.shared.web.ApiException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** {@link EvidenceRecords} over the record view of {@link EvidenceService}. */
@Component
class AgentEvidenceRecords implements EvidenceRecords, EvidenceTexts {

  private final EvidenceStore store;
  private final EvidenceService evidence;
  private final EvidenceReadingService readings;

  /** A real model answers, so only invented data may be given to it (ADR-0023 amendment 2). */
  private final boolean realModel;

  AgentEvidenceRecords(
      EvidenceStore store,
      EvidenceService evidence,
      EvidenceReadingService readings,
      @Value("${psc.agent-runtime.mode:}") String mode) {
    // Unless the start says otherwise, a connected AI service counts as one with a real model.
    this.realModel = !"simulated".equals(mode);
    this.readings = readings;
    this.store = store;
    this.evidence = evidence;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> fromElsewhere(UUID assessmentId, Set<UUID> evidenceIds) {
    return store.fromElsewhere(assessmentId, evidenceIds);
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
      if (staysHere(evidenceId)) {
        view.remove("sourceResource");
      }
      return Optional.of(view);
    } catch (ApiException e) {
      // Outside the bound product scope: absent.
      return Optional.empty();
    }
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Text> current(UUID evidenceId) throws EvidenceContent.Unavailable {
    return readings.searchable(evidenceId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean staysHere(UUID evidenceId) {
    return realModel && store.fromRealSystem(evidenceId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public TextPage text(UUID evidenceId, UUID assessmentId, int page) {
    if (staysHere(evidenceId)) {
      throw ApiException.conflict("CONFLICT", "This evidence is not given to the AI");
    }
    return readings.textForAgent(evidenceId, assessmentId, page);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Integer> locate(UUID evidenceId, UUID assessmentId, List<String> quotes) {
    return readings.locate(evidenceId, assessmentId, quotes);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean maps(UUID evidenceId, UUID versionId) {
    return store.maps(evidenceId, versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public UUID currentVersion(UUID evidenceId, UUID assessmentId) {
    return readings.currentVersion(evidenceId, assessmentId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public UUID checkAnswers(
      UUID evidenceId,
      int evidenceVersion,
      UUID assessmentId,
      String requirementId,
      String definitionId,
      Map<String, JsonNode> answers) {
    return readings.checkAnswers(
        evidenceId, evidenceVersion, assessmentId, requirementId, definitionId, answers);
  }
}
