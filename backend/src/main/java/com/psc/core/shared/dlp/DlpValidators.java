package com.psc.core.shared.dlp;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tests of the Python engine that confirm a match ({@code psc_dlp/validators.py}), so that both
 * programs come to the same answer. {@code dlp-examples.json} is run against both.
 */
final class DlpValidators {

  private static final Pattern TRACK_NUMBER = Pattern.compile("[0-9]{13,19}");
  private static final Pattern BITMAP = Pattern.compile("[0-9A-Fa-f]{16}");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final HexFormat HEX = HexFormat.of();

  /** Card number, track data, PIN data and cryptogram: as in the Python engine. */
  private static final Set<Integer> SENSITIVE_TAGS =
      Set.of(0x5A, 0x57, 0x56, 0x9F6B, 0x9F1F, 0x9F20, 0x99, 0x9F26);

  private static final int MAX_DEPTH = 8;

  private DlpValidators() {}

  /** The end of the confirmed value that starts at {@code start}, or -1. */
  static int confirmed(String validator, String text, int start, int end) {
    return switch (validator) {
      case "" -> end;
      case "track_pan" -> track(text.substring(start, end)) ? end : -1;
      case "jwt" -> token(text.substring(start, end)) ? end : -1;
      case "iso8583" -> iso8583(text, start);
      case "emv_tlv" -> chipData(text.substring(start, end)) ? end : -1;
      default -> throw new IllegalStateException("DLP validator: " + validator);
    };
  }

  private static boolean track(String value) {
    Matcher number = TRACK_NUMBER.matcher(value);
    return number.find() && DlpRuleset.isPan(number.group());
  }

  private static boolean token(String value) {
    try {
      byte[] header = Base64.getUrlDecoder().decode(value.substring(0, value.indexOf('.')));
      JsonNode decoded = JSON.readTree(new String(header, StandardCharsets.UTF_8));
      return decoded.isObject() && decoded.has("alg");
    } catch (IllegalArgumentException | JacksonException e) {
      return false;
    }
  }

  /** Message type, bitmap with field 2 present, then a card number with its length before it. */
  private static int iso8583(String text, int start) {
    int at = start + 4;
    if (at + 16 > text.length() || !BITMAP.matcher(text.substring(at, at + 16)).matches()) {
      return -1;
    }
    int first = Character.digit(text.charAt(at), 16);
    if ((first & 0x4) == 0) {
      return -1;
    }
    at += 16;
    if ((first & 0x8) != 0) {
      if (at + 16 > text.length() || !BITMAP.matcher(text.substring(at, at + 16)).matches()) {
        return -1;
      }
      at += 16;
    }
    if (at + 2 > text.length()
        || !asciiDigit(text.charAt(at))
        || !asciiDigit(text.charAt(at + 1))) {
      return -1;
    }
    int length = Integer.parseInt(text.substring(at, at + 2));
    int end = at + 2 + length;
    return end <= text.length() && DlpRuleset.isPan(text.substring(at + 2, end)) ? end : -1;
  }

  private static boolean asciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean chipData(String run) {
    String digits = run.replace(" ", "");
    byte[] data = bytes(digits);
    Set<Integer> tags = new HashSet<>();
    int count = elements(data, 0, data.length, 0, tags);
    if (count >= 2 && tags.stream().anyMatch(SENSITIVE_TAGS::contains)) {
      return true;
    }
    // One stray digit in front shifts every byte.
    return cardElement(data) || cardElement(bytes(digits.substring(1)));
  }

  private static byte[] bytes(String digits) {
    return HEX.parseHex(digits.substring(0, digits.length() - digits.length() % 2));
  }

  /** The number of BER-TLV elements that fill exactly this part, or -1 if it is something else. */
  private static int elements(byte[] data, int from, int to, int depth, Set<Integer> tags) {
    if (depth > MAX_DEPTH) {
      return -1;
    }
    int at = from;
    int count = 0;
    while (at < to) {
      int first = data[at++] & 0xFF;
      int tag = first;
      if ((first & 0x1F) == 0x1F) {
        boolean ended = false;
        for (int i = 0; i < 3 && !ended; i++) {
          if (at >= to) {
            return -1;
          }
          int next = data[at++] & 0xFF;
          tag = (tag << 8) | next;
          ended = (next & 0x80) == 0;
        }
        if (!ended) {
          return -1;
        }
      }
      if (at >= to) {
        return -1;
      }
      int length = data[at++] & 0xFF;
      if ((length & 0x80) != 0) {
        int octets = length & 0x7F;
        if (octets < 1 || octets > 2 || at + octets > to) {
          return -1;
        }
        length = 0;
        for (int i = 0; i < octets; i++) {
          length = (length << 8) | (data[at++] & 0xFF);
        }
      }
      if (length == 0 || at + length > to) {
        return -1;
      }
      if ((first & 0x20) != 0) {
        int inner = elements(data, at, at + length, depth + 1, tags);
        if (inner < 0) {
          return -1;
        }
        count += inner;
      }
      if (tag == 0x5A && !cardNumber(data, at, length)) {
        return -1;
      }
      tags.add(tag);
      count++;
      at += length;
    }
    return count;
  }

  private static boolean cardNumber(byte[] data, int from, int length) {
    String digits = HEX.formatHex(data, from, from + length).toUpperCase(Locale.ROOT);
    return onlyDigitsAndPan(digits.replaceFirst("F+$", ""));
  }

  /** A card number (5A), or track data that starts with one (57), at any place. */
  private static boolean cardElement(byte[] data) {
    for (int i = 0; i < data.length - 8; i++) {
      int length = data[i + 1] & 0xFF;
      if (i + 2 + length > data.length) {
        continue;
      }
      if (data[i] == 0x5A && length >= 6 && length <= 10 && cardNumber(data, i + 2, length)) {
        return true;
      }
      if (data[i] == 0x57 && length >= 9 && length <= 19) {
        String digits = HEX.formatHex(data, i + 2, i + 2 + length).toUpperCase(Locale.ROOT);
        int separator = digits.indexOf('D');
        if (separator > 0 && onlyDigitsAndPan(digits.substring(0, separator))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean onlyDigitsAndPan(String digits) {
    return !digits.isEmpty()
        && digits.chars().allMatch(c -> c >= '0' && c <= '9')
        && DlpRuleset.isPan(digits);
  }
}
