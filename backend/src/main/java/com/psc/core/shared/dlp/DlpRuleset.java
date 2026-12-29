package com.psc.core.shared.dlp;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The versioned DLP rule set (ADR-0010 amendment 1), packaged from the evidence service's rule file
 * so every unit uses one definition. Core applies the rules marked {@code logScrub} to its log
 * output (ADR-0013, a secondary control) and pins the version on new assessments.
 */
public final class DlpRuleset {

  /** Classpath location of the packaged rule file (copied at build time, never edited here). */
  public static final String RESOURCE = "dlp/dlp-rules.json";

  private record ScrubRule(
      String category, Pattern pattern, int[] groups, String validator, boolean logs) {

    boolean luhn() {
      return "pan".equals(validator);
    }
  }

  /**
   * A long run of hexadecimal digits. The Python engine takes such a run apart (EMV data); in text
   * a person types it has no other use, so {@link #clean} removes it whole.
   */
  private static final Pattern HEX_RUN =
      Pattern.compile("(?<![0-9A-Za-z])[0-9A-Fa-f][0-9A-Fa-f ]{18,8190}[0-9A-Fa-f](?![0-9A-Za-z])");

  /**
   * PINs and passwords in sentences. They also find harmless words, so they are not part of the set
   * that decides about whole files: here a word too many is cut out, and the writer sees it.
   */
  private static final List<ScrubRule> SENTENCES =
      List.of(
          new ScrubRule(
              "pin",
              Pattern.compile(
                  "(?i)\\bpins?\\b[ \\t:=]{0,4}(?:(?!iso\\b)[a-z]{1,16}[ \\t:=]{1,4}){0,6}"
                      + "([0-9]{4,12})(?![0-9])"),
              new int[] {1},
              "",
              false),
          new ScrubRule(
              "password",
              Pattern.compile(
                  "(?i)\\b(?:password|passphrase|passcode|passwort|secret)\\b[ \\t]{1,4}"
                      + "(?:(?:is|was|now|still)[ \\t:=]{1,4}){1,3}[\"']?"
                      + "(?=[^\\s]{0,255}[0-9!@#$%^&*+=])([^\\s\"',;<>]{4,256})"),
              new int[] {1},
              "",
              false));

  private static final int MIN_HEX = 20;
  private static final double MIN_ENTROPY = 3.5;

  private final String version;
  private final List<ScrubRule> scrubRules;

  private DlpRuleset(String version, List<ScrubRule> scrubRules) {
    this.version = version;
    this.scrubRules = scrubRules;
  }

  private static volatile DlpRuleset packaged;

  /** The packaged rule set; throws {@link IllegalStateException} if it is missing or invalid. */
  public static DlpRuleset packaged() {
    DlpRuleset current = packaged;
    if (current == null) {
      synchronized (DlpRuleset.class) {
        if (packaged == null) {
          packaged = load();
        }
        current = packaged;
      }
    }
    return current;
  }

  public String version() {
    return version;
  }

  static DlpRuleset load() {
    try (InputStream in = DlpRuleset.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("DLP rule set is not packaged: " + RESOURCE);
      }
      return parse(JsonMapper.builder().build().readTree(in));
    } catch (IOException | JacksonException | PatternSyntaxException e) {
      throw new IllegalStateException("DLP rule set cannot be read", e);
    }
  }

  static DlpRuleset parse(JsonNode document) {
    if (!"psc-dlp-ruleset/1".equals(document.path("schema").asString(""))) {
      throw new IllegalStateException("DLP rule set schema");
    }
    String version = document.path("version").asString("");
    if (!version.matches("[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}")) {
      throw new IllegalStateException("DLP rule set version");
    }
    List<ScrubRule> rules = new ArrayList<>();
    for (JsonNode rule : document.path("rules")) {
      String validator = rule.path("validator").asString("");
      Pattern pattern =
          "emv_tlv".equals(validator) ? HEX_RUN : Pattern.compile(rule.path("pattern").asString());
      JsonNode groupNode = rule.path("group");
      int[] groups;
      if (groupNode.isArray()) {
        groups = new int[groupNode.size()];
        for (int i = 0; i < groups.length; i++) {
          groups[i] = groupNode.get(i).asInt();
        }
      } else {
        groups = new int[] {groupNode.asInt(0)};
      }
      int available = pattern.matcher("").groupCount();
      for (int group : groups) {
        if (group < 0 || group > available) {
          throw new IllegalStateException("DLP rule group: " + rule.path("id").asString());
        }
      }
      rules.add(
          new ScrubRule(
              rule.path("category").asString(),
              pattern,
              groups,
              validator,
              rule.path("logScrub").asBoolean(false)));
    }
    if (rules.stream().noneMatch(ScrubRule::logs)) {
      throw new IllegalStateException("DLP rule set has no log-scrubbing rules");
    }
    return new DlpRuleset(version, List.copyOf(rules));
  }

  /**
   * The text with every log-scrubbing match replaced by {@code [REDACTED:<category>]}. A line with
   * non-ASCII characters is also scrubbed in normalised form (Unicode digits and dashes folded,
   * invisible and combining characters removed); if that finds anything, the normalised, scrubbed
   * line is returned instead.
   */
  public String scrub(String text) {
    return replaced(text, false);
  }

  /**
   * Like {@link #scrub} with every rule of the set, also those too eager for logs: for text a
   * person typed, before it is stored.
   */
  public String clean(String text) {
    return replaced(text, true);
  }

  private String replaced(String text, boolean every) {
    String scrubbed = replacedAscii(text, every);
    if (isAscii(text)) {
      return scrubbed;
    }
    String normalised = normalise(text);
    String scrubbedNormalised = replacedAscii(normalised, every);
    return scrubbedNormalised.equals(normalised) ? scrubbed : scrubbedNormalised;
  }

  private String replacedAscii(String text, boolean every) {
    String current = text;
    for (ScrubRule rule : scrubRules) {
      if (every || rule.logs()) {
        current = apply(rule, current);
      }
    }
    if (every) {
      for (ScrubRule rule : SENTENCES) {
        current = apply(rule, current);
      }
    }
    return current;
  }

  private static boolean isAscii(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) > 0x7F) {
        return false;
      }
    }
    return true;
  }

  /** The same folding as the Python engine's normalise(). */
  static String normalise(String text) {
    StringBuilder folded = new StringBuilder(text.length());
    // Per code point, as in Python: combining marks are dropped rather than composed (review N6).
    text.codePoints()
        .forEach(cp ->
            folded.append(
                Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC)));
    StringBuilder out = new StringBuilder(folded.length());
    folded
        .codePoints()
        .forEach(cp -> {
          int type = Character.getType(cp);
          if (cp == '\f' || cp == 0x0B) {
            out.append(' ');
          } else if (cp < 0x80) {
            out.appendCodePoint(cp);
          } else if (type == Character.FORMAT
              || type == Character.NON_SPACING_MARK
              || type == Character.ENCLOSING_MARK) {
            return;
          } else if (type == Character.DECIMAL_DIGIT_NUMBER) {
            out.append((char) ('0' + Character.digit(cp, 10)));
          } else if (type == Character.DASH_PUNCTUATION) {
            out.append('-');
          } else if (type == Character.SPACE_SEPARATOR
              || type == Character.LINE_SEPARATOR
              || type == Character.PARAGRAPH_SEPARATOR
              || cp == 0x85) {
            out.append(' ');
          } else {
            out.appendCodePoint(cp);
          }
        });
    return out.toString();
  }

  private static String apply(ScrubRule rule, String text) {
    Matcher m = rule.pattern().matcher(text);
    StringBuilder out = null;
    int position = 0;
    int from = 0;
    while (from <= text.length() && m.find(from)) {
      int[] span;
      if (rule.luhn()) {
        span = panSpan(text, m.start(), m.end());
        if (span == null) {
          // A rejected candidate must not consume the text after its start (review 1.5a H1).
          from = m.start() + 1;
          continue;
        }
        // Continue after the confirmed PAN: a second one may start inside the candidate (N4).
        from = Math.max(m.start() + 1, span[1]);
      } else {
        from = Math.max(m.end(), m.start() + 1);
        span = actSpan(rule, m);
        if (span != null && !confirmed(rule.validator(), text.substring(span[0], span[1]))) {
          continue;
        }
      }
      if (span == null || span[0] < position) {
        continue;
      }
      if (out == null) {
        out = new StringBuilder(text.length());
      }
      out.append(text, position, span[0]).append("[REDACTED:").append(rule.category()).append(']');
      position = span[1];
    }
    if (out == null) {
      return text;
    }
    return out.append(text, position, text.length()).toString();
  }

  private static boolean confirmed(String validator, String value) {
    return switch (validator) {
      case "entropy" -> looksRandom(value);
      case "emv_tlv" -> value.chars().filter(c -> c != ' ').count() >= MIN_HEX;
      default -> true;
    };
  }

  /** The same test as the Python validator: mixed characters, close to random. */
  private static boolean looksRandom(String value) {
    boolean digit = value.chars().anyMatch(Character::isDigit);
    boolean mixed =
        value.chars().anyMatch(Character::isUpperCase)
            && value.chars().anyMatch(Character::isLowerCase);
    double bits = 0;
    for (long count :
        value
            .chars()
            .boxed()
            .collect(
                java.util.stream.Collectors.groupingBy(
                    c -> c, java.util.stream.Collectors.counting()))
            .values()) {
      double share = (double) count / value.length();
      bits -= share * Math.log(share) / Math.log(2);
    }
    return (digit || mixed) && bits >= MIN_ENTROPY;
  }

  private static int[] actSpan(ScrubRule rule, Matcher m) {
    for (int group : rule.groups()) {
      if (m.start(group) >= 0 && m.start(group) < m.end(group)) {
        return new int[] {m.start(group), m.end(group)};
      }
    }
    return null;
  }

  /**
   * True when a run of whole digit groups in the match is a PAN: 13 to 19 digits, a payment
   * network's first digit and a valid Luhn check (the same test as the Python validator).
   */
  static boolean containsPan(String text, int from, int to) {
    return panSpan(text, from, to) != null;
  }

  /** The longest run of whole digit groups in [from, to) that is a PAN, or null. */
  static int[] panSpan(String text, int from, int to) {
    List<int[]> groups = new ArrayList<>();
    Matcher digits = DIGIT_GROUP.matcher(text).region(from, to);
    while (digits.find()) {
      groups.add(new int[] {digits.start(), digits.end()});
    }
    int[] best = null;
    int bestLength = 0;
    for (int i = 0; i < groups.size(); i++) {
      StringBuilder candidate = new StringBuilder();
      for (int j = i; j < groups.size(); j++) {
        candidate.append(text, groups.get(j)[0], groups.get(j)[1]);
        if (candidate.length() > 19) {
          break;
        }
        if (candidate.length() > bestLength && isPan(candidate)) {
          best = new int[] {groups.get(i)[0], groups.get(j)[1]};
          bestLength = candidate.length();
        }
      }
    }
    return best;
  }

  private static final Pattern DIGIT_GROUP = Pattern.compile("[0-9]{1,19}");

  static boolean isPan(CharSequence digits) {
    int length = digits.length();
    if (length < 13 || length > 19 || "23456".indexOf(digits.charAt(0)) < 0) {
      return false;
    }
    int sum = 0;
    for (int i = 0; i < length; i++) {
      int d = digits.charAt(length - 1 - i) - '0';
      if (i % 2 == 1) {
        d *= 2;
        if (d > 9) {
          d -= 9;
        }
      }
      sum += d;
    }
    return sum % 10 == 0;
  }
}
