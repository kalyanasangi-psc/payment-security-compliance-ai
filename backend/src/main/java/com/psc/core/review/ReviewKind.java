package com.psc.core.review;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** Review task kinds ({@code ReviewTask.kind} in the API contract). */
public enum ReviewKind {
  PROFILE_CONFIRMATION,
  SCOPE_APPROVAL,
  NOT_APPLICABLE_APPROVAL,
  FINDING_ACCEPTANCE,
  VERIFICATION_ESCALATION,
  TEST_PLAN_APPROVAL,
  REMEDIATION_CLOSURE,
  REPORT_APPROVAL,
  MIGRATION_APPROVAL,
  PACK_ADVISORY_REVIEW,
  /** An AI escalation (request_human_review, verification disagreement); increment 1.6a. */
  AI_REVIEW_REQUEST,
  /** Whether a decision still holds after the architecture, facts or evidence changed (P1). */
  CHANGE_CONFIRMATION;

  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static Optional<ReviewKind> fromCode(String code) {
    return Arrays.stream(values()).filter(k -> k.code().equals(code)).findFirst();
  }
}
