package com.psc.core.evidence;

import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Json;
import java.net.http.HttpResponse;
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

  /** What {@link #keyReview} says; a passage the AI may quote. */
  public static final String KEY_REVIEW = "The yearly key review was performed.";

  /** Accepted evidence that says {@link #KEY_REVIEW}. */
  public static UUID keyReview(
      EvidenceIntake intake, UUID tenantId, Actor by, String assessmentId, String... requirements) {
    return readable(
        intake,
        tenantId,
        by,
        assessmentId,
        "{\"format\":\"text\",\"units\":[{\"name\":\"a.txt\",\"format\":\"text\",\"content\":\""
            + KEY_REVIEW
            + "\"}]}",
        requirements);
  }

  /** Creates an upload and runs it to parsed (received, scanned clean, parsed). */
  public static UUID parsedUpload(
      EvidenceIntake intake, Actor by, String assessmentId, String... requirements) {
    UUID upload = EvidenceFlow.upload(by, assessmentId, requirements);
    EvidenceFlow.toParsed(intake, upload);
    return upload;
  }

  /** The same for a file that replaces the evidence. */
  public static UUID parsedReplacement(
      EvidenceIntake intake, Actor by, String assessmentId, UUID evidence, String requirement) {
    HttpResponse<String> response = EvidenceFlow.replace(by, assessmentId, evidence, requirement);
    UUID upload = UUID.fromString(Json.read(response.body()).path("uploadId").asString());
    EvidenceFlow.toParsed(intake, upload);
    return upload;
  }

  /** The DLP stage's acceptance report for a parsed upload; the same report on every call. */
  public static EvidenceIntake.Result acceptReport(
      EvidenceIntake intake, UUID tenantId, UUID upload) {
    return intake.accepted(upload, EvidenceFlow.cleaned(tenantId, upload));
  }
}
