package com.psc.core.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** JSON parsing for tests (Jackson 3, as used by Core and the schema validator). */
public final class Json {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private Json() {}

  public static JsonNode read(String body) {
    return MAPPER.readTree(body);
  }
}
