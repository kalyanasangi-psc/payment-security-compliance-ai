package com.psc.pack.semver;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Semantic versions and npm-style ranges limited to space-separated comparators ({@code >=1.0.0
 * <2.0.0}, {@code =1.2.3}, {@code 1.2.3}). Pre-release tags never satisfy a range.
 */
public record Semver(int major, int minor, int patch, String preRelease)
    implements Comparable<Semver> {

  private static final Pattern VERSION =
      Pattern.compile("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(-[0-9A-Za-z.-]+)?$");
  private static final Pattern COMPARATOR = Pattern.compile("^(>=|<=|>|<|=)?(.+)$");

  public static Semver parse(String text) {
    Matcher m = VERSION.matcher(text.trim());
    if (!m.matches()) {
      throw new IllegalArgumentException("not a semantic version: " + text);
    }
    return new Semver(
        Integer.parseInt(m.group(1)),
        Integer.parseInt(m.group(2)),
        Integer.parseInt(m.group(3)),
        m.group(4) == null ? "" : m.group(4).substring(1));
  }

  /** True when {@code version} satisfies every comparator in {@code range}. */
  public static boolean satisfies(String version, String range) {
    Semver v = parse(version);
    if (!v.preRelease().isEmpty()) {
      return false;
    }
    String trimmed = range.trim();
    if (trimmed.isEmpty() || trimmed.contains("||")) {
      throw new IllegalArgumentException("unsupported range: " + range);
    }
    for (String part : trimmed.split("\\s+")) {
      Matcher m = COMPARATOR.matcher(part);
      if (!m.matches()) {
        throw new IllegalArgumentException("unsupported range: " + range);
      }
      int c = v.compareTo(parse(m.group(2)));
      String op = m.group(1) == null ? "=" : m.group(1);
      boolean ok =
          switch (op) {
            case ">=" -> c >= 0;
            case "<=" -> c <= 0;
            case ">" -> c > 0;
            case "<" -> c < 0;
            default -> c == 0;
          };
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int compareTo(Semver o) {
    int c = Integer.compare(major, o.major);
    if (c == 0) {
      c = Integer.compare(minor, o.minor);
    }
    if (c == 0) {
      c = Integer.compare(patch, o.patch);
    }
    if (c == 0 && !preRelease.equals(o.preRelease)) {
      c =
          preRelease.isEmpty()
              ? 1
              : o.preRelease.isEmpty() ? -1 : preRelease.compareTo(o.preRelease);
    }
    return c;
  }
}
