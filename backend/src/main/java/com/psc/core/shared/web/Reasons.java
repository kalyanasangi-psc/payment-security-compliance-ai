package com.psc.core.shared.web;

/** The reason a person gives for a decision (FR-REV-04, FR-VAL-02). */
public final class Reasons {

  /** Letters and symbols that are drawn as nothing: Hangul fillers and the empty Braille cell. */
  private static final String EMPTY_LETTERS = "\u115f\u1160\u3164\uffa0\u2800";

  private Reasons() {}

  /** Refuses a missing reason and one that shows nothing: blanks and invisible characters. */
  public static void require(String reason) {
    if (!visible(reason)) {
      throw ApiException.badRequest("RATIONALE_REQUIRED", "Give a reason for this decision");
    }
  }

  /** The same rule for a stored reason: records from before it was enforced may show nothing. */
  public static boolean visible(String reason) {
    return reason != null && !reason.codePoints().allMatch(Reasons::invisible);
  }

  private static boolean invisible(int c) {
    int type = Character.getType(c);
    return Character.isWhitespace(c)
        || Character.isSpaceChar(c)
        || Character.isISOControl(c)
        || type == Character.FORMAT
        || type == Character.NON_SPACING_MARK
        || type == Character.UNASSIGNED
        || EMPTY_LETTERS.indexOf(c) >= 0;
  }
}
