package com.psc.core.evidence;

import java.util.Optional;
import java.util.UUID;

/**
 * Port implemented by the connections module: where a collected file came from (ADR-0010 amendment
 * 17). Everything in it was recorded by Core; trust, method and source of evidence never come from
 * a pipeline stage or a browser.
 */
public interface CollectionOrigins {

  /**
   * @param sourceSystem the kind of system, for example {@code github}
   * @param sourceResource what was read there
   * @param scanResult results of a scanner, not settings read directly
   * @param resultSha256 checksum of the file the collector made
   */
  record Origin(
      String sourceSystem,
      String sourceResource,
      String collectorVersion,
      boolean scanResult,
      String resultSha256) {}

  /** The origin of a job of the bound tenant that delivered a result. */
  Optional<Origin> of(UUID jobId);
}
