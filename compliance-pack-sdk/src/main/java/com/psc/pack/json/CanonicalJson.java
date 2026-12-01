package com.psc.pack.json;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Canonical JSON (RFC 8785 subset) shared by step-up digests (ADR-0032 §4) and pack bundles
 * (ADR-0033 §2): object keys sorted by code point, no whitespace, RFC 8785 string escaping. Only
 * strings, integers, booleans, null, arrays and objects are allowed; floating-point numbers are
 * rejected so the encoding is unambiguous.
 */
public final class CanonicalJson {

  private CanonicalJson() {}

  public static String canonicalize(JsonNode node) {
    StringBuilder out = new StringBuilder();
    write(node, out);
    return out.toString();
  }

  /** Hex SHA-256 of the canonical form of {@code value} (converted to a JSON tree first). */
  public static String sha256Hex(JsonMapper json, Object value) {
    return java.util.HexFormat.of().formatHex(sha256(canonicalize(json.valueToTree(value))));
  }

  public static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void write(JsonNode node, StringBuilder out) {
    if (node == null || node.isNull() || node.isMissingNode()) {
      out.append("null");
    } else if (node.isObject()) {
      List<Map.Entry<String, JsonNode>> fields = new ArrayList<>(node.properties());
      fields.sort(Map.Entry.comparingByKey(CanonicalJson::compare));
      out.append('{');
      for (int i = 0; i < fields.size(); i++) {
        if (i > 0) {
          out.append(',');
        }
        string(fields.get(i).getKey(), out);
        out.append(':');
        write(fields.get(i).getValue(), out);
      }
      out.append('}');
    } else if (node.isArray()) {
      out.append('[');
      for (int i = 0; i < node.size(); i++) {
        if (i > 0) {
          out.append(',');
        }
        write(node.get(i), out);
      }
      out.append(']');
    } else if (node.isString()) {
      string(node.asString(), out);
    } else if (node.isBoolean()) {
      out.append(node.asBoolean());
    } else if (node.isIntegralNumber()) {
      out.append(node.bigIntegerValue().toString());
    } else {
      throw new IllegalArgumentException(
          "unsupported JSON value in canonical JSON: " + node.getNodeType());
    }
  }

  /** Code-point order of strings (RFC 8785 key order). */
  public static int compare(String a, String b) {
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int ca = a.codePointAt(i);
      int cb = b.codePointAt(j);
      if (ca != cb) {
        return Integer.compare(ca, cb);
      }
      i += Character.charCount(ca);
      j += Character.charCount(cb);
    }
    return Integer.compare(a.length() - i, b.length() - j);
  }

  private static void string(String value, StringBuilder out) {
    int pos = 0;
    while (pos < value.length()) {
      char c = value.charAt(pos);
      boolean pairedHigh =
          Character.isHighSurrogate(c)
              && pos + 1 < value.length()
              && Character.isLowSurrogate(value.charAt(pos + 1));
      if (pairedHigh) {
        pos += 2;
      } else if (Character.isSurrogate(c)) {
        throw new IllegalArgumentException("unpaired surrogate in canonical JSON");
      } else {
        pos++;
      }
    }
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }
}
