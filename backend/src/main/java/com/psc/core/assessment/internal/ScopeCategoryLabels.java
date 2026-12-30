package com.psc.core.assessment.internal;

import java.util.Map;

/**
 * The category of a scope decision as text: the label of the pinned pack version. Decisions from
 * before the packs named their categories (ADR-0033 amendment 6) hold one of five fixed values.
 * Their words are kept here, and only here, so that history stays readable; the list is closed and
 * no new decision can use it.
 */
final class ScopeCategoryLabels {

  private static final Map<String, String> EARLIER =
      Map.of(
          "cde", "Cardholder data environment",
          "connected_to", "Connected to it",
          "security_impacting", "Affects its security",
          "out_of_scope_candidate", "Probably out of scope",
          "other", "Other");

  private ScopeCategoryLabels() {}

  /** Null for a decision without a category. */
  static String of(String category, Map<String, String> ofPack) {
    if (category == null) {
      return null;
    }
    String label = ofPack.get(category);
    // The identifier itself, when the pack fails verification and cannot be read.
    return label != null ? label : EARLIER.getOrDefault(category, category);
  }
}
