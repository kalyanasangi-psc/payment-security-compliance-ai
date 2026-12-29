package com.psc.core.commercial;

import java.util.Locale;

/** Something a company can use only so much of. */
public enum Quota {
  /** Millionths of a US dollar in this calendar month (UTC), with what running AI may still use. */
  AI_COST,
  /** AI runs at the same time. */
  AI_RUNS,
  /** Bytes of evidence, files that are still being checked included. */
  STORAGE,
  /** Assessments that are not closed. */
  ASSESSMENTS;

  /** API and database name, for example {@code ai_cost}. */
  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }
}
