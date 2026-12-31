package com.psc.core.shared.dlp;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.springframework.web.util.HtmlUtils;

/** Text with URL escapes and character references resolved, as the Python engine reads it. */
final class EncodedText {

  /** Nested encodings ({@code %2520}) up to this depth. */
  private static final int LAYERS = 3;

  /** References without their semicolon are read, too, as browsers do. */
  private static final Pattern NUMBER =
      Pattern.compile("&#(?:[xX]([0-9A-Fa-f]{1,6})|([0-9]{1,7}));?");

  private EncodedText() {}

  static String decoded(String text) {
    if (text.indexOf('%') < 0 && text.indexOf('&') < 0) {
      return text;
    }
    String current = text;
    for (int layer = 0; layer < LAYERS; layer++) {
      String next = references(escapes(current));
      if (next.equals(current)) {
        break;
      }
      current = next;
    }
    return current;
  }

  private static String escapes(String text) {
    StringBuilder out = new StringBuilder(text.length());
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    int at = 0;
    while (at < text.length()) {
      char c = text.charAt(at);
      int high = c == '%' && at + 2 < text.length() ? hex(text.charAt(at + 1)) : -1;
      int low = high >= 0 ? hex(text.charAt(at + 2)) : -1;
      if (low >= 0) {
        bytes.write(high * 16 + low);
        at += 3;
        continue;
      }
      out.append(bytes.toString(StandardCharsets.UTF_8)).append(c == '+' ? ' ' : c);
      bytes.reset();
      at++;
    }
    return out.append(bytes.toString(StandardCharsets.UTF_8)).toString();
  }

  private static int hex(char c) {
    return c < 0x80 ? Character.digit(c, 16) : -1;
  }

  private static String references(String text) {
    String numbers =
        NUMBER
            .matcher(text)
            .replaceAll(m -> {
              int code =
                  m.group(1) != null
                      ? Integer.parseInt(m.group(1), 16)
                      : Integer.parseInt(m.group(2));
              return Character.isValidCodePoint(code) && code > 0
                  ? java.util.regex.Matcher.quoteReplacement(Character.toString(code))
                  : "";
            });
    return HtmlUtils.htmlUnescape(numbers);
  }
}
