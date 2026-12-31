package com.psc.pack.validate;

/** What a scope category of a pack means, for the SDK and for Core alike. */
public final class ScopeCategories {

  private ScopeCategories() {}

  /**
   * The only decision a category goes with: {@code out} for {@code inScope: no}, {@code in} for
   * everything else. A component that still needs investigation, or of which the pack says nothing,
   * stays in scope: neither ever stands for an exclusion.
   */
  public static String decision(String inScope) {
    return "no".equals(inScope) ? "out" : "in";
  }

  /**
   * Whether an English name is made only of characters that everybody can see and tell apart:
   * printable ASCII with single spaces inside. One closed rule, since the ways to write two names
   * that look the same in Unicode have no end.
   */
  public static boolean plain(String label) {
    return label.matches("[!-~]+( [!-~]+)*");
  }

  /** A plain name for comparing: case makes no difference. */
  public static String name(String label) {
    return label.toLowerCase(java.util.Locale.ROOT);
  }
}
