package com.psc.core.transition.internal.guard;

import com.psc.core.transition.Dimension;

/** The current values of one requirement's dimensions. */
public record CurrentStatus(
    String requirementId,
    boolean critical,
    String applicability,
    String evidenceCollection,
    String evidenceValidation,
    String testing,
    String finding,
    String remediation,
    String approval,
    long rowVersion) {

  public String value(Dimension dimension) {
    return switch (dimension) {
      case APPLICABILITY -> applicability;
      case EVIDENCE_COLLECTION -> evidenceCollection;
      case EVIDENCE_VALIDATION -> evidenceValidation;
      case TESTING -> testing;
      case FINDING -> finding;
      case REMEDIATION -> remediation;
      case APPROVAL -> approval;
    };
  }
}
