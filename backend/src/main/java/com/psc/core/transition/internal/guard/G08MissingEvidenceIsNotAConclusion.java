package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.APPLICABILITY;
import static com.psc.core.transition.Dimension.FINDING;

import java.util.Optional;

/**
 * G8: missing evidence is never a conclusion. Not Satisfied needs evidence that shows the failure
 * (otherwise the finding is missing_evidence); not-applicable is never inferred from missing
 * evidence. The cited evidence must be a non-empty subset of the requirement's evidence (review
 * 1.5b M3).
 */
public final class G08MissingEvidenceIsNotAConclusion implements Guard {

  @Override
  public Optional<GuardResult> check(GuardContext c) {
    Proposal p = c.proposal();
    if (p.is(FINDING, "not_satisfied")
        && (c.evidence().isEmpty() || c.evidence().get().evidenceIds().isEmpty())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G8_NO_EVIDENCE_FOR_FAILURE",
              "Not Satisfied needs evidence of the failure; use missing_evidence"));
    }
    if (p.is(FINDING, "not_satisfied") && !Evidence.citesBasis(p, c.evidence().get())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G8_EVIDENCE_NOT_CITED",
              "Not Satisfied must cite evidence that supports this requirement"));
    }
    if ((p.is(APPLICABILITY, "not_applicable") || p.is(FINDING, "not_applicable"))
        && c.vocabulary().infersFromMissingEvidence(p.rationale())) {
      return Optional.of(
          GuardResult.reject(
              "GUARDRAIL_G8_NA_FROM_MISSING_EVIDENCE",
              "Non-applicability is never inferred from missing evidence"));
    }
    return Optional.empty();
  }
}
