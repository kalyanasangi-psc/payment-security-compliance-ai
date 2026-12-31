package com.psc.core.packregistry.internal;

import java.util.List;

/** An operator command refused or failed, with a stable code. */
public final class OperatorException extends Exception {

  private static final long serialVersionUID = 1L;

  private final String code;
  private final transient List<String> issues;

  public OperatorException(String code, String message) {
    this(code, message, List.of());
  }

  /** {@code issues}: for the operator's screen only; they can repeat values of the pack. */
  public OperatorException(String code, String message, List<String> issues) {
    super(message);
    this.code = code;
    this.issues = List.copyOf(issues);
  }

  public List<String> issues() {
    return issues;
  }

  public String code() {
    return code;
  }
}
