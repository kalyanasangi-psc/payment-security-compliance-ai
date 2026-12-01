package com.psc.core.transition.internal.guard;

import java.util.Map;

/** A guard's reason: stable code ({@code GUARDRAIL_G<n>_...}) and a fixed message. */
public record Violation(String code, String message) {

  public Map<String, String> asMap() {
    return Map.of("code", code, "message", message);
  }
}
