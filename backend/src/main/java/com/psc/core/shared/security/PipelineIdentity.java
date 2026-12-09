package com.psc.core.shared.security;

import java.util.Locale;

/**
 * A pipeline stage's service identity on the internal listener (increment 1.5c, ADR-0010): taken
 * only from the verified client certificate's subject, never from the request.
 */
public enum PipelineIdentity {
  SCANNER,
  PARSER,
  DLP;

  /** Lower-case name used in configuration, audit details and the contract document. */
  public String id() {
    return name().toLowerCase(Locale.ROOT);
  }
}
