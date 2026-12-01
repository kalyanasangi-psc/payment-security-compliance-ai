package com.psc.core.transition.internal.guard;

import static com.psc.core.transition.Dimension.EVIDENCE_VALIDATION;
import static com.psc.core.transition.Dimension.FINDING;

/** Helpers shared by the evidence guards (G2-G4). */
final class Evidence {

  private Evidence() {}

  /** Proposals that claim evidence is good enough: finding satisfied or validation sufficient. */
  static boolean claimsSufficiency(Proposal p) {
    return p.is(FINDING, "satisfied") || p.is(EVIDENCE_VALIDATION, "sufficient");
  }

  /** The downgrade target for "evidence not good enough" in the proposal's dimension. */
  static String insufficient(Proposal p) {
    return p.dimension() == FINDING ? "insufficient_evidence" : "insufficient";
  }

  /** Numeric trust level of {@code T<n>_...}, or -1 when unknown. */
  static int trust(String level) {
    if (level == null || level.length() < 2 || level.charAt(0) != 'T') {
      return -1;
    }
    int end = 1;
    while (end < level.length() && Character.isDigit(level.charAt(end))) {
      end++;
    }
    return end == 1 ? -1 : Integer.parseInt(level.substring(1, end));
  }
}
