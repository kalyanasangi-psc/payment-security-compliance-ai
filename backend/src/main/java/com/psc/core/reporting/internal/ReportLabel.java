package com.psc.core.reporting.internal;

import java.util.Arrays;
import java.util.Locale;

/**
 * The mandatory labels a report can have today (FR-REP-03). "Qualified assessor reviewed" and
 * "formally approved" need assessors who are allowed to say so (B-02) and do not exist here.
 */
enum ReportLabel {
  INTERNAL_READINESS("Internal readiness assessment"),
  CUSTOMER_REVIEWED("Customer-reviewed report");

  /** On every page and sheet of every report. */
  static final String STATEMENT =
      "This report shows internal readiness. It is no certification and no official assessment"
          + " result.";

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
