package com.psc.core.shared.web;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** An error returned to the caller as {@code application/problem+json} with a stable code. */
public final class ApiException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final HttpStatus status;
  private final String code;
  private final transient List<Map<String, String>> violations;
  // Further problem members (agent tool errors: storedResult, ADR-0003 amendment 2); never
  // internal.
  private final transient Map<String, Object> properties = new java.util.LinkedHashMap<>();

  public ApiException(HttpStatus status, String code, String detail) {
    this(status, code, detail, List.of());
  }

  private ApiException(
      HttpStatus status, String code, String detail, List<Map<String, String>> violations) {
    super(detail);
    this.status = status;
    this.code = code;
    this.violations = List.copyOf(violations);
  }

  /** Each violation has a stable {@code code} and a {@code message} (Problem.violations). */
  public List<Map<String, String>> violations() {
    return violations;
  }

  /**
   * 422 rejection by compliance guardrails (or another rule set) listing every violation; the
   * problem code is the first violation's code.
   */
  public static ApiException rejected(String detail, List<Map<String, String>> violations) {
    if (violations.isEmpty()) {
      throw new IllegalArgumentException("a rejection lists at least one violation");
    }
    return new ApiException(
        HttpStatus.UNPROCESSABLE_CONTENT, violations.get(0).get("code"), detail, violations);
  }

  /** An error with an explicit status, stable code and violations (agent tool errors, 1.6a). */
  public static ApiException of(
      HttpStatus status, String code, String detail, List<Map<String, String>> violations) {
    return new ApiException(status, code, detail, violations);
  }

  public HttpStatus status() {
    return status;
  }

  /** Adds a problem member (written by ProblemHandler); returns this exception. */
  public ApiException withProperty(String name, Object value) {
    properties.put(name, value);
    return this;
  }

  /** Further problem members, in insertion order. */
  public Map<String, Object> properties() {
    return java.util.Collections.unmodifiableMap(properties);
  }

  public String code() {
    return code;
  }

  /** Outside the caller's scope or absent: always 404, never 403 (no existence oracle). */
  public static ApiException notFound() {
    return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Resource not found");
  }

  public static ApiException forbidden(String code, String detail) {
    return new ApiException(HttpStatus.FORBIDDEN, code, detail);
  }

  public static ApiException badRequest(String code, String detail) {
    return new ApiException(HttpStatus.BAD_REQUEST, code, detail);
  }

  public static ApiException unauthorized() {
    return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign-in required");
  }

  public static ApiException conflict(String code, String detail) {
    return new ApiException(HttpStatus.CONFLICT, code, detail);
  }
}
