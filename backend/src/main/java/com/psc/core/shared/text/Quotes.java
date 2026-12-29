package com.psc.core.shared.text;

/**
 * Whether quoted words stand in a text. Spaces and line breaks count as one space. A quote says
 * something only if it is made of whole words and is at least {@value #MIN} characters long or a
 * whole line: single letters and parts of words stand in any text.
 */
public final class Quotes {

  static final int MIN = 8;

  private Quotes() {}

  public static boolean holds(String text, String quote) {
    String wanted = oneLine(quote);
    return !wanted.isEmpty()
        && (longEnough(wanted) || isLine(text, wanted))
        && inWords(oneLine(text), wanted);
  }

  /** Enough characters to be a quote without being a whole line. */
  public static boolean longEnough(String wanted) {
    return wanted.codePointCount(0, wanted.length()) >= MIN;
  }

  public static boolean isLine(String text, String wanted) {
    return text.lines().anyMatch(line -> oneLine(line).equals(wanted));
  }

  /** Whether the words stand in the text, not as a part of longer words. */
  public static boolean inWords(String text, String wanted) {
    if (wanted.isEmpty()) {
      return false;
    }
    for (int at = text.indexOf(wanted); at >= 0; at = text.indexOf(wanted, at + 1)) {
      int end = at + wanted.length();
      boolean starts =
          at == 0
              || !Character.isLetterOrDigit(text.codePointBefore(at))
              || !Character.isLetterOrDigit(text.codePointAt(at));
      boolean ends =
          end == text.length()
              || !Character.isLetterOrDigit(text.codePointBefore(end))
              || !Character.isLetterOrDigit(text.codePointAt(end));
      if (starts && ends) {
        return true;
      }
    }
    return false;
  }

  public static String oneLine(String text) {
    return text.replaceAll("\\s+", " ").strip();
  }
}
