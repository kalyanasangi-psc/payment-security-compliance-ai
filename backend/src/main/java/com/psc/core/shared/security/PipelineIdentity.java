package com.psc.core.shared.security;

import java.util.Locale;

/**
 * A pipeline service's identity on the internal listener (increment 1.5c, ADR-0010): taken only
 * from the verified client certificate's subject, never from the request.
 */
public enum PipelineIdentity {
  SCANNER,
  PARSER,
  DLP,
  /** Deletes what stuck uploads leave behind; reports no stage (ADR-0010 amendment 10). */
  SWEEPER,
  /** Reads connected systems for collection jobs; reports no stage (ADR-0023 amendment 2). */
  COLLECTOR,
  /** Runs permitted security tests; reports no stage (ADR-0012 amendment 1). */
  TESTER;

  /** Lower-case name used in configuration, audit details and the contract document. */
  public String id() {
    return name().toLowerCase(Locale.ROOT);
  }
}
