package com.psc.pack.rules;

import com.psc.pack.json.CanonicalJson;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

/**
 * Converts JSON facts into CEL-compatible values and looks up dotted fact paths. Facts are bounded
 * (depth, element count, string length) and integers only, matching the canonical JSON used for
 * evaluation digests; maps are ordered by code point so equal digests mean equal inputs.
 */
public final class Facts {

  static final int MAX_DEPTH = 16;
  static final int MAX_ELEMENTS = 10_000;
  static final int MAX_STRING = 10_000;

  private Facts() {}

  /** JSON → Map/List/Long/Boolean/String; JSON null becomes absent. */
  public static Map<String, Object> fromJson(JsonNode node) {
    Object value = convert(node, 0, new int[] {0});
    @SuppressWarnings("unchecked")
    Map<String, Object> map = value instanceof Map<?, ?> ? (Map<String, Object>) value : Map.of();
    return map;
  }

  private static Object convert(JsonNode node, int depth, int[] count) {
    if (node == null || node.isNull() || node.isMissingNode()) {
      return null;
    }
    if (depth > MAX_DEPTH || ++count[0] > MAX_ELEMENTS) {
      throw new IllegalArgumentException("facts exceed the size limits");
    }
    if (node.isObject()) {
      Map<String, Object> map = new TreeMap<>(CanonicalJson::compare);
      for (Map.Entry<String, JsonNode> e : node.properties()) {
        Object v = convert(e.getValue(), depth + 1, count);
        if (v != null) {
          map.put(e.getKey(), v);
        }
      }
      return map;
    }
    if (node.isArray()) {
      List<Object> list = new ArrayList<>();
      for (JsonNode item : node) {
        Object v = convert(item, depth + 1, count);
        if (v != null) {
          list.add(v);
        }
      }
      return list;
    }
    if (node.isBoolean()) {
      return node.asBoolean();
    }
    if (node.isIntegralNumber()) {
      return node.asLong();
    }
    if (node.isNumber()) {
      throw new IllegalArgumentException("non-integer facts are not supported");
    }
    String text = node.asString();
    if (text.length() > MAX_STRING) {
      throw new IllegalArgumentException("fact string too long");
    }
    return text;
  }

  /** True when the dotted path resolves to a non-null value. */
  public static boolean present(Map<String, Object> facts, String path) {
    Object current = facts;
    for (String part : path.split("\\.")) {
      if (!(current instanceof Map<?, ?> map) || !map.containsKey(part) || map.get(part) == null) {
        return false;
      }
      current = map.get(part);
    }
    return true;
  }
}
