package com.psc.core.shared.dlp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Text with URL escapes and character references resolved, as the Python engine reads it. */
final class EncodedText {

  /** Nested encodings ({@code %2520}) up to this depth. */
  private static final int LAYERS = 3;

  private static final Charset WINDOWS = Charset.forName("windows-1252");

  /** References without their semicolon are read, too, as browsers do. */
  private static final Pattern NUMBER =
      Pattern.compile("&#(?:[xX]0*([0-9A-Fa-f]{1,6})(?![0-9A-Fa-f])|0*([0-9]{1,7})(?![0-9]));?");

  private static final Pattern NAME = Pattern.compile("&([A-Za-z][A-Za-z0-9]{0,31};?)");

  /** All names of HTML 5; those that browsers also read without a semicolon are in it twice. */
  private static final Map<String, String> NAMES = names();

  private EncodedText() {}

  private static Map<String, String> names() {
    try (InputStream in =
        EncodedText.class.getClassLoader().getResourceAsStream("dlp/character-names.txt")) {
      Map<String, String> found = new HashMap<>();
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (!line.startsWith("#")) {
          String[] parts = line.split(" ");
          StringBuilder characters = new StringBuilder();
          for (int i = 1; i < parts.length; i++) {
            characters.appendCodePoint(Integer.parseInt(parts[i], 16));
          }
          found.put(parts[0], characters.toString());
        }
      }
      return Map.copyOf(found);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The text after each layer that decoding changes. A later layer can split what one shows. */
  static List<String> layers(String text) {
    List<String> layers = new ArrayList<>();
    if (text.indexOf('%') < 0 && text.indexOf('&') < 0 && text.indexOf('+') < 0) {
      return layers;
    }
    String current = text;
    for (int layer = 0; layer < LAYERS; layer++) {
      String next = references(escapes(current));
      if (next.equals(current)) {
        break;
      }
      layers.add(next);
      current = next;
    }
    return layers;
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
              if (code >= 0x80 && code <= 0x9F) { // read as Windows characters, such as a dash
                return new String(new byte[] {(byte) code}, WINDOWS);
              }
              return Character.isValidCodePoint(code) && code > 0
                  ? Matcher.quoteReplacement(Character.toString(code))
                  : "";
            });
    return NAME.matcher(numbers).replaceAll(m -> Matcher.quoteReplacement(character(m.group(1))));
  }

  /** As browsers and Python read it: the whole name, or the longest beginning that is one. */
  private static String character(String name) {
    for (int end = name.length(); end > 1; end--) {
      String found = NAMES.get(name.substring(0, end));
      if (found != null) {
        return found + name.substring(end);
      }
    }
    return "&" + name;
  }
}
