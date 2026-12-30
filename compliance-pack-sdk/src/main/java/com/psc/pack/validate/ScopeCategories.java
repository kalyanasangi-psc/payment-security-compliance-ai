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
   * A name as a reader sees it: case, blanks, invisible characters and ways to write an accent make
   * no difference.
   */
  public static String name(String label) {
    return java.text.Normalizer.normalize(label, java.text.Normalizer.Form.NFKC)
        .replaceAll("\\p{Cf}", "")
        .replaceAll("[\\s\\p{Z}]+", " ")
        .strip()
        .toLowerCase(java.util.Locale.ROOT);
  }
}
