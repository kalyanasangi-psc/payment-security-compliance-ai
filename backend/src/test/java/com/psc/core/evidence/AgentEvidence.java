package com.psc.core.evidence;

import com.psc.core.support.AssessmentWorld.Actor;
import java.util.UUID;

/** Public entry to the synthetic evidence flow for tests outside the evidence package. */
public final class AgentEvidence {

  private AgentEvidence() {}

  /** Uploads and accepts synthetic evidence for the requirements; returns the evidence id. */
  public static UUID accepted(
      EvidenceIntake intake, UUID tenantId, Actor by, String assessmentId, String... requirements) {
    UUID upload = EvidenceFlow.upload(by, assessmentId, requirements);
    return EvidenceFlow.accept(intake, tenantId, upload);
  }
}
