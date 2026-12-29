package com.psc.core.assessment.internal;

import com.psc.core.assessment.ScopeProposals;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** {@link ScopeProposals} over {@link AssessmentService}. */
@Component
class AgentScopeProposals implements ScopeProposals {

  private final AssessmentService assessments;
  private final JsonMapper json;

  AgentScopeProposals(AssessmentService assessments, JsonMapper json) {
    this.assessments = assessments;
    this.json = json;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<String> decided(UUID versionId) {
    return assessments.decidedComponents(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, Object> propose(
      UUID assessmentId,
      String componentRef,
      String category,
      String decision,
      String justification,
      UUID agentRunId,
      List<Map<String, String>> citations) {
    return assessments.proposeScope(
        assessmentId,
        componentRef,
        category,
        decision,
        justification,
        Objects.requireNonNull(agentRunId, "agentRunId"),
        json.writeValueAsString(citations));
  }
}
