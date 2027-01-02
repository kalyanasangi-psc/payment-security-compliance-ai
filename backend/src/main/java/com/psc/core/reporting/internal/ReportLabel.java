package com.psc.core.reporting.internal;

import java.util.Arrays;
import java.util.Locale;

/**
 * The mandatory labels a report can have today (FR-REP-03, FR-ASR-05). "Qualified assessor
 * reviewed" comes only from a sign-off (ADR-0025 amendment). "Formally approved" needs a body that
 * is allowed to say so (B-02) and does not exist here.
 */
enum ReportLabel {
  /** Holds a text of the AI that no second person has reviewed yet. */
  AI_GENERATED_DRAFT("AI-generated draft"),
  INTERNAL_READINESS("Internal readiness assessment"),
  CUSTOMER_REVIEWED("Customer-reviewed report"),
  QUALIFIED_ASSESSOR_REVIEWED("Qualified-assessor-reviewed report");

  /** On every page and sheet of every report. */
  static final String STATEMENT =
      "This report shows internal readiness. It is no certification and no official assessment"
          + " result.";

  /** Added when the sign-off rests on an invented qualification. */
  static final String SAMPLE =
      " The standard and the assessor's qualification are invented samples.";

  static String statement(boolean sample) {
    return sample ? STATEMENT + SAMPLE : STATEMENT;
  }

  private final String text;

  ReportLabel(String text) {
    this.text = text;
  }

  String text() {
    return text;
  }

  String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  static ReportLabel of(String code) {
    return Arrays.stream(values()).filter(l -> l.code().equals(code)).findFirst().orElseThrow();
  }
}
