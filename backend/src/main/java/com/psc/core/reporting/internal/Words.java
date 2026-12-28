package com.psc.core.reporting.internal;

import java.util.Map;
import java.util.Optional;

/** Codes of the API as readable text in reports. */
final class Words {

  static final String NONE = "None recorded";
  static final String WAITING = "Waiting for acceptance";

  private static final Map<String, String> TEXT =
      Map.ofEntries(
          Map.entry("not_applicable_pending_approval", "Not applicable, waiting for approval"),
          Map.entry("conditionally_applicable", "Applicable under conditions"),
          Map.entry("assessment_in_progress", "Being assessed"),
          Map.entry("closure_submitted", "Reported as done, waiting for a decision"),
          Map.entry("cde", "Cardholder data environment"),
          Map.entry("connected_to", "Connected to it"),
          Map.entry("security_impacting", "Affects its security"),
          Map.entry("out_of_scope_candidate", "Probably out of scope"),
          Map.entry("in", "In scope"),
          Map.entry("out", "Out of scope"),
          Map.entry("human", "A person"),
          Map.entry("ai", "Written by AI"),
          Map.entry("core", "The platform"),
          Map.entry("review", "A review"),
          Map.entry("rule", "A rule of the compliance pack"),
          Map.entry("completed", "Closed after the internal review"),
          Map.entry("superseded", "Closed, replaced by a newer version"),
          Map.entry("cancelled", "Cancelled"),
          Map.entry("approved_readiness", "Internal review completed"),
          Map.entry("T0_ai_generated_draft", "Draft written by AI"));

  private Words() {}

  static String of(String code) {
    String known = TEXT.get(code);
    if (known != null) {
      return known;
    }
    String text = code.replaceFirst("^T\\d_", "").replace('_', ' ');
    return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }

  /**
   * The result of a requirement. A conclusion that no second person has accepted is never shown as
   * final (FR-VAL-06).
   */
  static String result(Map<String, Object> status) {
    String finding = String.valueOf(status.get("finding"));
    boolean accepted = status.get("humanAcceptance") != null;
    return switch (finding) {
      case "satisfied" -> accepted ? of(finding) : WAITING;
      case "not_satisfied" -> accepted ? of(finding) : "Not satisfied, waiting for acceptance";
      default -> of(finding);
    };
  }

  static String orNone(String text) {
    return Optional.ofNullable(text).filter(t -> !t.isBlank()).orElse(NONE);
  }
}
