package com.psc.core.agentrun.internal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Validates tool inputs against the {@code agent-tools.json} input schemas. A deliberately small
 * JSON Schema subset (type, required, properties, additionalProperties false, enum, min/maxLength,
 * pattern, format uuid, minimum, maximum, items, min/maxItems, uniqueItems, description): a schema
 * using any other keyword, or an object schema without {@code additionalProperties: false}, is
 * refused when the catalogue loads (fail closed). Errors name the JSON pointer and the rule, never
 * the value.
 */
final class InputSchema {

  private static final Set<String> KEYWORDS =
      Set.of(
          "type",
          "required",
          "properties",
          "additionalProperties",
          "enum",
          "minLength",
          "maxLength",
          "pattern",
          "format",
          "minimum",
          "maximum",
          "items",
          "minItems",
          "maxItems",
          "uniqueItems",
          "description");

  private static final Pattern UUID_FORMAT =
      Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

  private final JsonNode schema;
  private final java.util.Map<String, Pattern> patterns = new java.util.HashMap<>();

  private InputSchema(JsonNode schema) {
    this.schema = schema;
    check(schema, "");
  }

  /** Compiles a schema, refusing unsupported keywords. */
  static InputSchema of(JsonNode schema) {
    return new InputSchema(schema);
  }

  /** Violations as {@code pointer: rule}; empty when valid. */
  List<String> validate(JsonNode value) {
    List<String> errors = new ArrayList<>();
    validate(schema, value, "", errors);
    return errors;
  }

  private void check(JsonNode s, String at) {
    if (s == null || !s.isObject()) {
      throw new IllegalStateException("schema at '" + at + "' is not an object");
    }
    for (String keyword : s.propertyNames()) {
      if (!KEYWORDS.contains(keyword)) {
        throw new IllegalStateException("unsupported schema keyword " + keyword + " at " + at);
      }
    }
    // Keyword values of the wrong JSON type are refused, never silently ignored (fail closed).
    for (String integer : List.of("minLength", "maxLength", "minItems", "maxItems")) {
      if (s.has(integer) && !s.get(integer).isIntegralNumber()) {
        throw new IllegalStateException(integer + " at " + at + " must be an integer");
      }
    }
    if (s.has("uniqueItems") && !s.get("uniqueItems").isBoolean()) {
      throw new IllegalStateException("uniqueItems at " + at + " must be a boolean");
    }
    if (s.has("format") && !"uuid".equals(s.path("format").asString())) {
      throw new IllegalStateException("unsupported format at " + at);
    }
    if (s.has("pattern")) {
      patterns.put(at, Pattern.compile(s.path("pattern").asString()));
    }
    if (types(s).contains("object") || s.has("properties")) {
      JsonNode additional = s.get("additionalProperties");
      if (additional == null || !additional.isBoolean() || additional.booleanValue()) {
        throw new IllegalStateException("object schema at " + at + " must forbid extra members");
      }
      for (var entry : s.path("properties").properties()) {
        check(entry.getValue(), at + "/" + entry.getKey());
      }
    }
    if (s.has("items")) {
      check(s.get("items"), at + "/items");
    }
  }

  private static Set<String> types(JsonNode s) {
    Set<String> types = new HashSet<>();
    JsonNode type = s.get("type");
    if (type == null) {
      return types;
    }
    if (type.isArray()) {
      type.forEach(t -> types.add(t.asString()));
    } else {
      types.add(type.asString());
    }
    return types;
  }

  private void validate(JsonNode s, JsonNode v, String at, List<String> errors) {
    Set<String> types = types(s);
    if (!types.isEmpty() && types.stream().noneMatch(t -> is(t, v))) {
      errors.add(at + ": type");
      return;
    }
    if (s.has("enum")) {
      boolean found = false;
      for (JsonNode allowed : s.get("enum")) {
        found |= allowed.equals(v);
      }
      if (!found) {
        errors.add(at + ": enum");
        return;
      }
    }
    if (v.isString()) {
      String text = v.asString();
      int length = text.codePointCount(0, text.length());
      if (s.has("minLength") && length < s.get("minLength").asInt()) {
        errors.add(at + ": minLength");
      }
      if (s.has("maxLength") && length > s.get("maxLength").asInt()) {
        errors.add(at + ": maxLength");
      }
      Pattern pattern = patterns.get(at);
      if (pattern != null && !pattern.matcher(text).matches()) {
        errors.add(at + ": pattern");
      }
      if (s.has("format") && !uuid(text)) {
        errors.add(at + ": format");
      }
    }
    if (v.isNumber()) {
      if (s.has("minimum") && v.doubleValue() < s.get("minimum").doubleValue()) {
        errors.add(at + ": minimum");
      }
      if (s.has("maximum") && v.doubleValue() > s.get("maximum").doubleValue()) {
        errors.add(at + ": maximum");
      }
    }
    if (v.isArray()) {
      if (s.has("minItems") && v.size() < s.get("minItems").asInt()) {
        errors.add(at + ": minItems");
      }
      if (s.has("maxItems") && v.size() > s.get("maxItems").asInt()) {
        errors.add(at + ": maxItems");
        return;
      }
      if (s.path("uniqueItems").asBoolean(false)) {
        java.util.Set<JsonNode> seen = new java.util.HashSet<>();
        for (JsonNode item : v) {
          if (!seen.add(item)) {
            errors.add(at + ": uniqueItems");
            break;
          }
        }
      }
      if (s.has("items")) {
        for (JsonNode item : v) {
          validate(s.get("items"), item, at + "/items", errors);
        }
      }
    }
    if (v.isObject()) {
      JsonNode properties = s.path("properties");
      for (JsonNode required : s.path("required")) {
        if (!v.has(required.asString())) {
          errors.add(at + "/" + required.asString() + ": required");
        }
      }
      for (String name : v.propertyNames()) {
        if (!properties.has(name)) {
          // The member name is model text: report only that an unknown member was present.
          errors.add(at + ": additionalProperties");
          continue;
        }
        validate(properties.get(name), v.get(name), at + "/" + name, errors);
      }
    }
  }

  private static boolean is(String type, JsonNode v) {
    return switch (type) {
      case "object" -> v.isObject();
      case "array" -> v.isArray();
      case "string" -> v.isString();
      case "integer" -> v.isIntegralNumber();
      case "number" -> v.isNumber();
      case "boolean" -> v.isBoolean();
      case "null" -> v.isNull();
      default -> false;
    };
  }

  private static boolean uuid(String text) {
    if (!UUID_FORMAT.matcher(text).matches()) {
      return false;
    }
    return UUID.fromString(text).toString().equals(text);
  }
}
