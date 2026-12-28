package com.psc.core.assessment.internal;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The assessment lifecycle (ADR-0025 amendment 1): allowed edges between the 19 states. Exit
 * predicates are computed by {@link LifecyclePredicates}; {@code approved_readiness} is entered
 * only through completion and {@code cancelled} from any open state.
 */
final class Lifecycle {

  static final String CANCELLED = "cancelled";
  static final String APPROVED = "approved_readiness";
  static final String MONITORING = "monitoring";

  /** States that end the version's open life. */
  static final Set<String> FINAL = Set.of(APPROVED, MONITORING, CANCELLED);

  /** Workflow version pinned to every assessment version (pins.workflowVersion). */
  static final String WORKFLOW_VERSION = "1.0.0";

  private static final Map<String, List<String>> EDGES =
      Map.ofEntries(
          Map.entry("created", List.of("discovery")),
          Map.entry("discovery", List.of("profile_confirmation")),
          Map.entry("profile_confirmation", List.of("scoping", "discovery")),
          Map.entry("scoping", List.of("scope_review")),
          Map.entry("scope_review", List.of("applicability", "scoping", "discovery")),
          Map.entry("applicability", List.of("planning")),
          Map.entry("planning", List.of("collection")),
          Map.entry("collection", List.of("testing_authorization", "validation")),
          Map.entry("testing_authorization", List.of("pending_test_results")),
          Map.entry("pending_test_results", List.of("validation")),
          Map.entry("validation", List.of("verification", "scoping")),
          Map.entry("verification", List.of("gap_analysis")),
          Map.entry("gap_analysis", List.of("reporting", "remediation")),
          Map.entry("remediation", List.of("validation", "reporting")),
          Map.entry("reporting", List.of("final_review")),
          Map.entry("final_review", List.of("collection")),
          Map.entry(APPROVED, List.of(MONITORING)),
          Map.entry(MONITORING, List.of()),
          Map.entry(CANCELLED, List.of()));

  private Lifecycle() {}

  /** The states that may follow, in the order they are offered. */
  static List<String> next(String from) {
    return EDGES.getOrDefault(from, List.of());
  }

  static boolean known(String state) {
    return EDGES.containsKey(state);
  }

  /** True for an edge of the state machine (cancellation is checked separately). */
  static boolean edge(String from, String to) {
    return next(from).contains(to);
  }
}
