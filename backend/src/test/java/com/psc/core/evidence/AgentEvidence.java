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

  /** Accepted evidence with a cleaned document that can be read. */
  public static UUID readable(
      EvidenceIntake intake,
      UUID tenantId,
      Actor by,
      String assessmentId,
      String cleaned,
      String... requirements) {
    return EvidenceFlow.readable(intake, by, tenantId, assessmentId, cleaned, requirements);
  }

  /** Creates an upload and runs it to parsed (received, scanned clean, parsed). */
  public static UUID parsedUpload(
      EvidenceIntake intake, Actor by, String assessmentId, String... requirements) {
    UUID upload = EvidenceFlow.upload(by, assessmentId, requirements);
    EvidenceFlow.toParsed(intake, upload);
    return upload;
  }

  /** The DLP stage's acceptance report for a parsed upload; the same report on every call. */
  public static EvidenceIntake.Result acceptReport(
      EvidenceIntake intake, UUID tenantId, UUID upload) {
    return intake.accepted(upload, EvidenceFlow.cleaned(tenantId, upload));
  }
}
