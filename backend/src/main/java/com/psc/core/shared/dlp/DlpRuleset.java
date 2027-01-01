package com.psc.core.shared.dlp;

import com.psc.core.shared.text.VisibleText;
import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
      String category,
      Pattern pattern,
      int[] groups,
      String validator,
      boolean logs,
      boolean withholds,
      List<String> context,
      int contextWindow) {

    ScrubRule(String category, Pattern pattern, int group) {
      this(category, pattern, new int[] {group}, "", false, false, List.of(), 0);
    }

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
              1),
          new ScrubRule(
              "password",
              Pattern.compile(
                  "(?i)\\b(?:password|passphrase|passcode|passwort|secret)\\b[ \\t]{1,4}"
                      + "(?:(?:is|was|now|still)[ \\t:=]{1,4}){1,3}[\"']?"
                      + "(?=[^\\s]{0,255}[0-9!@#$%^&*+=])([^\\s\"',;<>]{4,256})"),
              1));

  /**
   * The same for text that is refused as a whole, such as a reason: only a PIN or password that is
   * given as one ("the PIN of the test card is ..."), not a number or a method that merely follows
   * the word ("the PIN policy of 2026", "the password is SHA-256 hashed").
   */
  private static final List<ScrubRule> STATEMENTS =
      List.of(
          new ScrubRule(
              "pin",
              Pattern.compile(
                  "(?i)\\bpin(?:s(?=[ \\t]{1,4}(?:are|were)\\b))?[ \\t]{1,4}"
                      + "(?:(?:of|for|on|to)[ \\t]{1,4}(?:[a-z]{1,16}[ \\t]{1,4}){1,5}?)?"
                      + "(?:(?:(?:is|was|are|were|now|still)[ \\t:=]{1,4}){1,3}"
                      + "|(?:(?:is|was|has|had|been|now)[ \\t]{1,4}){0,3}"
                      + "(?:changed|set|reset|updated)[ \\t]{1,4}to[ \\t:=]{1,4})[\"']?"
                      + "([0-9]{4,12})(?![0-9])"),
              1),
          new ScrubRule(
              "password",
              Pattern.compile(
                  "(?i)\\b(?:password|passphrase|passcode|passwort|secret)\\b[ \\t]{1,4}"
                      + "(?:(?:is|was|now|still)[ \\t:=]{1,4}){1,3}[\"']?"
                      + "(?!(?:sha-?(?:1|224|256|384|512)|sha3-(?:224|256|384|512)"
                      + "|aes-?(?:128|192|256)(?:-(?:gcm|cbc|ctr|ccm|xts))?|rsa-?(?:2048|3072|4096)"
                      + "|hmac-sha-?(?:1|256|384|512)|pbkdf2|argon2(?:id|i|d)?|md5|3des|base-?64"
                      + "|tls-?1\\.[0-3])(?:[\\s.,;:)\"']|$))"
                      + "(?=[^\\s]{0,255}[0-9!@#$%^&*+=])([^\\s\"',;<>]{4,256})"),
              1));

  /** An identifier (UUID) or a SHA-256 value as the platform writes them. */
  private static final Pattern IDENTIFIER =
      Pattern.compile(
          "(?<![0-9A-Za-z])(?:[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
              + "|[0-9a-f]{64})(?![0-9A-Za-z])");

  /** The tests that look at digits only, so that an identifier can pass them by chance. */
  private static final Set<String> NUMBERS = Set.of("pan", "track_pan", "iso8583", "emv_tlv");

  private static final int MAX_PASSES = 4;

  /** A rejected run of chip data is searched again this far before its end (Python engine). */
  private static final int CHIP_DATA_OVERLAP = 96;

  /** The shortest longest length of a pattern for a secret. */
  private static final int LONG_SECRET = 128;

  private static final String SECRET_ENDS = " \t\r\n\"',;&<>()[]{}";

  private static final int CHIP_DATA_PAIRS = 4096;

  private static final int MIN_HEX = 20;
  private static final double MIN_ENTROPY = 3.5;

  private final String version;
  private final List<ScrubRule> scrubRules;

  /**
   * The marks this class leaves behind; what is inside one was removed already. Only the exact
   * categories: anything else in such brackets is read like any other text.
   */
  private final Pattern marker;

  private DlpRuleset(String version, List<ScrubRule> scrubRules) {
    this.version = version;
    this.scrubRules = scrubRules;
    this.marker =
        Pattern.compile(
            Stream.concat(
                    Stream.of("pin", "password", "secret"),
                    scrubRules.stream().map(ScrubRule::category))
                .distinct()
                .map(Pattern::quote)
                .collect(Collectors.joining("|", "\\[REDACTED:(?:", ")]")));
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
      List<String> context = new ArrayList<>();
      rule.path("context").forEach(keyword -> context.add(keyword.asString()));
      rules.add(
          new ScrubRule(
              rule.path("category").asString(),
              pattern,
              groups,
              validator,
              rule.path("logScrub").asBoolean(false),
              "reject".equals(rule.path("action").asString()),
              context,
              rule.path("contextWindow").asInt(0)));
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
   * What the chat keeps of a message. First {@link #storable} on the text as written: were the
   * looser rules first, they could remove just the part by which a longer value is known. Then the
   * looser rules, also on what escapes stand for. Of a PIN only the digits go, not the message.
   */
  public String chat(String text) {
    String checked = storable(text, false, true);
    String kept = clean(checked);
    return escapesHide(checked, kept) ? "[REDACTED:secret]" : storable(kept, false, true);
  }

  /**
   * Whether the looser rules find more, or a longer value, once escapes are resolved: then to clean
   * and decode gives another text than to decode and clean.
   */
  private boolean escapesHide(String text, String cleaned) {
    String before = normalise(VisibleText.of(text));
    String after = normalise(VisibleText.of(cleaned));
    List<String> layersBefore = decoded(before).toList();
    List<String> layersAfter = decoded(after).toList();
    for (int i = 0; i < Math.max(layersBefore.size(), layersAfter.size()); i++) {
      before = i < layersBefore.size() ? layersBefore.get(i) : before;
      after = i < layersAfter.size() ? layersAfter.get(i) : after;
      if (!clean(before).equals(after) || !clean(after).equals(after)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Like {@link #scrub} with every rule of the set and with {@link #SENTENCES}: where a word too
   * many is cut out and the writer sees it. What is stored goes through {@link #chat}, {@link
   * #prohibited} or {@link #storable}.
   */
  public String clean(String text) {
    return replaced(text, true);
  }

  /**
   * Whether a text must not be stored (FR-ING-04): every rule of the set, with the same tests as
   * the evidence service, and PINs and passwords given in a sentence. Reads the text as written, as
   * people see it, and with URL escapes and character references resolved.
   */
  public boolean prohibited(String text) {
    return prohibited(text, false);
  }

  /** The same for a name or key of a thing, which may hold an identifier or fingerprint. */
  public boolean prohibitedDetail(String text) {
    return prohibited(text, true);
  }

  private boolean prohibited(String text, boolean keepIdentifiers) {
    if (found(normalise(text), keepIdentifiers)) {
      return true;
    }
    String visible = VisibleText.of(text);
    if (!visible.equals(text) && found(normalise(visible), keepIdentifiers)) {
      return true;
    }
    return decoded(visible).anyMatch(layer -> found(layer, keepIdentifiers));
  }

  /**
   * The text itself, or, if it is {@link #prohibited}, what may be stored of it: every such value
   * replaced by {@code [REDACTED:<category>]}. Of a text with data whose rule rejects, such as a
   * private key or a card's track, nothing stays: the rule may match only a part of it; nor of one
   * that shows its value only when decoded. For names nobody can be asked to change.
   */
  public String storable(String text) {
    return storable(text, false, false);
  }

  private String storable(String text, boolean keepIdentifiers, boolean cutPins) {
    String current = text;
    for (int pass = 0; pass < MAX_PASSES; pass++) {
      if (!prohibited(current, keepIdentifiers)) {
        return current;
      }
      String visible = normalise(VisibleText.of(current));
      List<String> forms = Stream.of(normalise(current), visible).distinct().toList();
      List<String> decoded = decoded(visible).toList();
      Optional<String> rejected =
          Stream.concat(forms.stream(), decoded.stream())
              .flatMap(form -> rejected(form, keepIdentifiers, cutPins).stream())
              .findFirst();
      if (rejected.isPresent()) {
        return "[REDACTED:" + rejected.get() + "]";
      }
      Optional<String> encoded = revealed(visible, decoded, keepIdentifiers);
      if (encoded.isPresent()) { // where such a value ends in the text as written is not known
        return "[REDACTED:" + encoded.get() + "]";
      }
      current = withoutFound(visible, keepIdentifiers);
    }
    return prohibited(current, keepIdentifiers) ? "[REDACTED:secret]" : current;
  }

  /**
   * For the details of the audit, which hold many identifiers and fingerprints: about one in 500 of
   * them contains, by chance, digits that look like a card number. Those stay; labelled secrets and
   * everything beside an identifier are replaced as in {@link #storable}.
   */
  public String storableDetail(String text) {
    return storable(text, true, false);
  }

  /** The category of the first rule that finds something and rejects. */
  private Optional<String> rejected(String text, boolean keepIdentifiers, boolean cutPins) {
    return scrubRules.stream()
        .filter(ScrubRule::withholds)
        .filter(rule -> !cutPins || !"pin".equals(rule.category()))
        .filter(rule ->
            !hits(rule, text, keepIdentifiers && NUMBERS.contains(rule.validator())).isEmpty())
        .map(ScrubRule::category)
        .findFirst();
  }

  /** A category of which decoding shows another value, a longer one, or one more. */
  private Optional<String> revealed(String visible, List<String> decoded, boolean keep) {
    List<String> shown = values(visible, keep).stream().map(Map.Entry::getValue).toList();
    return decoded.stream()
        .flatMap(layer -> {
          List<String> left = new ArrayList<>(shown);
          return values(layer, keep).stream().filter(e -> !left.remove(e.getValue()));
        })
        .map(Map.Entry::getKey)
        .findFirst();
  }

  /** Category and value of each hit. */
  private List<Map.Entry<String, String>> values(String text, boolean keepIdentifiers) {
    return hits(text, keepIdentifiers).stream()
        .map(h -> Map.entry(h.category(), text.substring(h.start(), h.end())))
        .toList();
  }

  /** What an escape stands for can be invisible, too. */
  private static Stream<String> decoded(String visible) {
    return EncodedText.layers(visible).stream().map(VisibleText::of).map(DlpRuleset::normalise);
  }

  private boolean found(String text, boolean keepIdentifiers) {
    return !hits(text, keepIdentifiers).isEmpty();
  }

  private record Hit(int start, int end, String category) {}

  private List<Hit> hits(String text, boolean keepIdentifiers) {
    return Stream.concat(scrubRules.stream(), STATEMENTS.stream())
        .flatMap(rule ->
            hits(rule, text, keepIdentifiers && NUMBERS.contains(rule.validator())).stream())
        .sorted(Comparator.comparingInt(Hit::start).thenComparingInt(Hit::end))
        .toList();
  }

  /**
   * Everything is looked for in the same text, and hits that overlap are replaced together: were
   * one replaced first, a rule for the longer value around it would not find that any more.
   */
  private String withoutFound(String text, boolean keepIdentifiers) {
    StringBuilder out = new StringBuilder(text.length());
    int position = 0;
    Hit open = null;
    for (Hit hit : hits(text, keepIdentifiers)) {
      if (open != null && hit.start() <= open.end()) {
        open = new Hit(open.start(), Math.max(open.end(), hit.end()), open.category());
        continue;
      }
      position = replace(out, text, position, open);
      open = hit;
    }
    position = replace(out, text, position, open);
    return out.append(text, position, text.length()).toString();
  }

  private static int replace(StringBuilder out, String text, int position, Hit hit) {
    if (hit == null) {
      return position;
    }
    out.append(text, position, hit.start()).append("[REDACTED:").append(hit.category()).append(']');
    return hit.end();
  }

  /** One rule as the Python engine applies it: confirmed, in its context, outside of a mark. */
  private List<Hit> hits(ScrubRule rule, String text, boolean keepIdentifiers) {
    boolean chipData = "emv_tlv".equals(rule.validator());
    Matcher m = rule.pattern().matcher(text);
    // Looked up once: a text can hold a hit at nearly every character.
    Spans marks = Spans.of(marker, text);
    Spans identifiers = keepIdentifiers ? Spans.of(IDENTIFIER, text) : null;
    SecretEnds ends = new SecretEnds(text);
    List<Hit> hits = new ArrayList<>();
    int from = 0;
    while (from <= text.length()) {
      int[] match =
          chipData ? hexRun(text, from) : m.find(from) ? new int[] {m.start(), m.end()} : null;
      if (match == null) {
        break;
      }
      if (chipData && identifiers != null) { // up to an identifier, and again after it
        int[] next = identifiers.firstTouching(match);
        if (next != null && next[0] <= match[0]) {
          from = next[1];
          continue;
        }
        if (next != null) {
          match[1] = next[0];
        }
      }
      int[] value;
      if (rule.luhn()) {
        value = panSpan(text, match[0], match[1]);
      } else if ("entropy".equals(rule.validator())) {
        // As in the Python engine: the whole match, with the name in front of the value.
        value = looksRandom(text.substring(match[0], match[1])) ? match : null;
      } else {
        int end = DlpValidators.confirmed(rule.validator(), text, match[0], match[1]);
        value = end < 0 ? null : new int[] {match[0], end};
      }
      if (value != null && identifiers != null && identifiers.firstTouching(value) != null) {
        from = match[0] + 1;
        continue;
      }
      if (value == null) {
        from = Math.max(match[0] + 1, resume(rule.validator(), match));
        continue;
      }
      from = Math.max(match[0] + 1, value[1]);
      if (!inContext(rule, text, value)) {
        continue;
      }
      int[] span = chipData || rule.groups()[0] == 0 ? value : actSpan(rule, m);
      if (span != null && !NUMBERS.contains(rule.validator())) {
        if (chipData || span[1] >= match[1]) { // else the rule itself saw the end, such as a quote
          span = new int[] {span[0], ends.of(span)};
        }
        // A value can hold the label of the next one: "password=a&x=password=...".
        from = Math.max(match[0] + 1, span[0]);
      }
      if (span != null && !marks.contain(span)) {
        hits.add(new Hit(span[0], span[1], rule.category()));
      }
    }
    return hits;
  }

  /**
   * The patterns have a longest length. Where a long secret goes on behind it, nobody knows its
   * end: the rest of the line goes, too. At a sign that ends a secret, such as a comma, it is
   * complete. What was looked up is kept: a text can hold a hit at every few characters, and each
   * would otherwise read to the same far end.
   */
  private static final class SecretEnds {
    private final String text;
    // From every position in [from, end] the next sign, or line end, is at "end".
    private int signFrom = 0;
    private int signEnd = -1;
    private int lineFrom = 0;
    private int lineEnd = -1;

    SecretEnds(String text) {
      this.text = text;
    }

    int of(int[] span) {
      int end = span[1];
      if (end + 2 < text.length()
          && text.charAt(end) == '%'
          && Character.digit(text.charAt(end + 1), 16) >= 0
          && Character.digit(text.charAt(end + 2), 16) >= 0) {
        // It goes on in URL escapes, which its pattern does not know.
        end = nextSign(end);
      }
      if (end - span[0] < LONG_SECRET
          || end == text.length()
          || SECRET_ENDS.indexOf(text.charAt(end)) >= 0) {
        return end;
      }
      return nextLine(end);
    }

    private int nextSign(int position) {
      if (position < signFrom || position > signEnd) {
        int end = position;
        while (end < text.length() && SECRET_ENDS.indexOf(text.charAt(end)) < 0) {
          end++;
        }
        signFrom = position;
        signEnd = end;
      }
      return signEnd;
    }

    private int nextLine(int position) {
      if (position < lineFrom || position > lineEnd) {
        int line = text.indexOf('\n', position);
        lineFrom = position;
        lineEnd = line < 0 ? text.length() : line;
      }
      return lineEnd;
    }
  }

  private static int resume(String validator, int[] match) {
    return switch (validator) {
      case "pan", "track_pan", "iso8583" -> match[0] + 1; // a real one may start inside
      case "emv_tlv" -> match[1] - CHIP_DATA_OVERLAP;
      default -> match[1];
    };
  }

  private static boolean inContext(ScrubRule rule, String text, int[] value) {
    if (rule.context().isEmpty()) {
      return true;
    }
    String window =
        text.substring(
                Math.max(0, value[0] - rule.contextWindow()),
                Math.min(text.length(), value[1] + rule.contextWindow()))
            .toLowerCase(Locale.ROOT);
    return rule.context().stream().anyMatch(window::contains);
  }

  /** Where a pattern matches in a text, in order; the matches do not overlap. */
  private record Spans(List<int[]> all) {

    static Spans of(Pattern pattern, String text) {
      return new Spans(
          pattern.matcher(text).results().map(r -> new int[] {r.start(), r.end()}).toList());
    }

    /** The first one that ends behind this place, or null. */
    private int[] endingAfter(int position) {
      int low = 0;
      int high = all.size();
      while (low < high) {
        int middle = (low + high) >>> 1;
        if (all.get(middle)[1] > position) {
          high = middle;
        } else {
          low = middle + 1;
        }
      }
      return low < all.size() ? all.get(low) : null;
    }

    int[] firstTouching(int[] span) {
      int[] first = endingAfter(span[0]);
      return first != null && first[0] < span[1] ? first.clone() : null;
    }

    boolean contain(int[] span) {
      int[] first = endingAfter(span[0]);
      return first != null && first[0] <= span[0] && span[1] <= first[1];
    }
  }

  /**
   * The next run of at least eight pairs of hexadecimal digits, each with one blank after it or
   * none: the pattern of the rule, without the recursion of {@link Pattern} for so many repeats.
   */
  private static int[] hexRun(String text, int from) {
    int start = from;
    while (start < text.length()) {
      int at = start;
      int pairs = 0;
      while (pairs < CHIP_DATA_PAIRS
          && at + 1 < text.length()
          && hexDigit(text.charAt(at))
          && hexDigit(text.charAt(at + 1))) {
        at += 2;
        pairs++;
        if (at < text.length() && text.charAt(at) == ' ') {
          at++;
        }
      }
      if (pairs >= 8) {
        return new int[] {start, at};
      }
      start++;
    }
    return null;
  }

  private static boolean hexDigit(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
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
