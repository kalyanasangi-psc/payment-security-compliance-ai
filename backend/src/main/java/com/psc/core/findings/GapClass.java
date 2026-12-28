package com.psc.core.findings;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The seven classes of FR-GAP-01, computed from a requirement status. Missing evidence is never a
 * failure, and a failure counts as confirmed only when a second person accepted the conclusion.
 */
public enum GapClass {
  CONFIRMED_CONTROL_FAILURE(true),
  POTENTIAL_WEAKNESS(true),
  CONFLICTING_EVIDENCE(true),
  MISSING_EVIDENCE(true),
  INSUFFICIENT_TESTING(true),
  UNRESOLVED_APPLICABILITY(false),
  UNASSESSED_REQUIREMENT(false);

  private static final Set<String> NO_GAP = Set.of("satisfied", "not_applicable");
  private static final Set<String> UNRESOLVED =
      Set.of("undetermined", "not_applicable_pending_approval", "conditionally_applicable");

  private final boolean fixable;

  GapClass(boolean fixable) {
    this.fixable = fixable;
  }

  /** Whether a measure can fix it; the others need a decision, not a fix. */
  public boolean fixable() {
    return fixable;
  }

  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The class of a requirement status ({@code requirementStatus}), or empty without a gap. */
  public static Optional<GapClass> of(Map<String, Object> status) {
    String applicability = String.valueOf(status.get("applicability"));
    String finding = String.valueOf(status.get("finding"));
    if ("not_applicable".equals(applicability)) {
      return Optional.empty();
    }
    if ("not_satisfied".equals(finding)) {
      return Optional.of(
          status.get("humanAcceptance") == null ? POTENTIAL_WEAKNESS : CONFIRMED_CONTROL_FAILURE);
    }
    if (UNRESOLVED.contains(applicability)) {
      return Optional.of(UNRESOLVED_APPLICABILITY);
    }
    if (NO_GAP.contains(finding)) {
      return Optional.empty();
    }
    return Optional.of(
        switch (finding) {
          case "conflicting_evidence" -> CONFLICTING_EVIDENCE;
          case "missing_evidence", "insufficient_evidence" -> MISSING_EVIDENCE;
          case "blocked" -> INSUFFICIENT_TESTING;
          default ->
              "conflicting".equals(status.get("evidenceValidation"))
                  ? CONFLICTING_EVIDENCE
                  : UNASSESSED_REQUIREMENT;
        });
  }
}
