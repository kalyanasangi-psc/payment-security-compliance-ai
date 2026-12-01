package com.psc.core.shared.web;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Binds and validates a raw JSON body. Step-up operations keep the raw tree because the step-up
 * digest is computed over exactly the JSON the client sent (ADR-0032 §4).
 */
@Component
public class Bodies {

  private final JsonMapper json;
  private final Validator validator;

  public Bodies(JsonMapper json, Validator validator) {
    this.json = json;
    this.validator = validator;
  }

  public <T> T bind(JsonNode raw, Class<T> type) {
    if (raw == null || !raw.isObject()) {
      throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
    T value;
    try {
      value = json.treeToValue(raw, type);
    } catch (JacksonException e) {
      throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
    Set<ConstraintViolation<T>> violations = validator.validate(value);
    if (!violations.isEmpty()) {
      throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
    return value;
  }
}
