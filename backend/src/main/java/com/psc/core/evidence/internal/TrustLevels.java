package com.psc.core.evidence.internal;

import java.util.List;

/** The ordered trust levels of {@code common.schema.json#/$defs/trustLevel} (A-03). */
final class TrustLevels {

  static final String MANUAL_UPLOAD = "T2_manual_upload";

  private static final List<String> ORDER =
      List.of(
          "T0_ai_generated_draft",
          "T1_customer_declaration",
          MANUAL_UPLOAD,
          "T3_automated_scanner",
          "T4_direct_system_api",
          "T5_signed_report",
          "T6_assessor_observation",
          "T7_laboratory_report");

  private TrustLevels() {}

  /** Position in the order, or -1 for an unknown level. */
  static int rank(String level) {
    return ORDER.indexOf(level);
  }
}
