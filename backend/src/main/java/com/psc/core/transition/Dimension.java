package com.psc.core.transition;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Requirement status dimensions (FR-ASM-03) with their values ({@code assessment.schema.json}).
 * Testing and evidence collection are written only by Core (G14, ADR-0025 amendment 1).
 */
public enum Dimension {
  APPLICABILITY(
      "applicability",
      "applicability",
      true,
      List.of(
          "undetermined",
          "applicable",
          "conditionally_applicable",
          "not_applicable_pending_approval",
          "not_applicable")),
  EVIDENCE_COLLECTION(
      "evidenceCollection",
      "evidence_collection",
      false,
      List.of("not_requested", "requested", "partially_collected", "collected", "blocked")),
  EVIDENCE_VALIDATION(
      "evidenceValidation",
      "evidence_validation",
      true,
      List.of(
          "not_validated",
          "sufficient",
          "insufficient",
          "missing",
          "outdated",
          "conflicting",
          "invalid",
          "specialist_review_required")),
  TESTING(
      "testing",
      "testing",
      false,
      List.of(
          "not_required",
          "planned",
          "awaiting_authorization",
          "authorized",
          "running",
          "pending_results",
          "completed",
          "blocked",
          "cancelled")),
  FINDING(
      "finding",
      "finding",
      true,
      List.of(
          "not_assessed",
          "assessment_in_progress",
          "satisfied",
          "not_satisfied",
          "insufficient_evidence",
          "missing_evidence",
          "conflicting_evidence",
          "not_applicable",
          "undetermined",
          "blocked",
          "specialist_review_required",
          "assessor_review_required")),
  REMEDIATION(
      "remediation",
      "remediation",
      true,
      List.of(
          "none",
          "open",
          "in_progress",
          "closure_submitted",
          "closed",
          "accepted_risk_not_permitted")),
  APPROVAL(
      "approval",
      "approval",
      false,
      List.of("not_required", "pending", "accepted", "rejected", "superseded"));

  private final String apiName;
  private final String column;
  private final boolean proposable;
  private final Set<String> values;

  Dimension(String apiName, String column, boolean proposable, List<String> values) {
    this.apiName = apiName;
    this.column = column;
    this.proposable = proposable;
    this.values = Set.copyOf(values);
  }

  /** Name in the API and schema (camelCase). */
  public String apiName() {
    return apiName;
  }

  /** Column and history name (snake_case). */
  public String column() {
    return column;
  }

  /** Whether humans and rules may propose values (false: written by Core only). */
  public boolean proposable() {
    return proposable;
  }

  public boolean allows(String value) {
    return values.contains(value);
  }

  public static Optional<Dimension> byApiName(String name) {
    return Arrays.stream(values()).filter(d -> d.apiName.equals(name)).findFirst();
  }
}
