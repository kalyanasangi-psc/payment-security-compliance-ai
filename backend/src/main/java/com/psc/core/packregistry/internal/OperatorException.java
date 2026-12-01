package com.psc.core.packregistry.internal;

/** An operator command refused or failed, with a stable code. */
public final class OperatorException extends Exception {

  private static final long serialVersionUID = 1L;

  private final String code;

  public OperatorException(String code, String message) {
    super(message);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
