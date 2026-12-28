package com.psc.core.shared.text;

import java.text.Normalizer;

/**
 * Text as people see it. Characters without a shape can split a word or a number, so that a check
 * misses what a reader then sees in one piece.
 */
public final class VisibleText {

  private VisibleText() {}

  /** Without control, invisible and unassigned characters; line breaks stay, tabs become blanks. */
  public static String of(String text) {
    return text.replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace('\t', ' ')
        .replaceAll(
            "[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Co}\\p{Cn}\\x{34F}\\x{115F}\\x{1160}\\x{17B4}\\x{17B5}"
                + "\\x{180B}-\\x{180F}\\x{2800}\\x{3164}\\x{FE00}-\\x{FE0F}\\x{FFA0}"
                + "\\x{E0100}-\\x{E01EF}&&[^\\n]]",
            "");
  }

  /**
   * Only for comparing: also without accents, and with one form for wide, narrow and small ones.
   */
  public static String folded(String text) {
    return Normalizer.normalize(of(text), Normalizer.Form.NFKD)
        .replaceAll("[\\p{Mn}\\p{Me}]", "")
        .replaceAll("[\\p{Z}\\n]+", " ");
  }
}
