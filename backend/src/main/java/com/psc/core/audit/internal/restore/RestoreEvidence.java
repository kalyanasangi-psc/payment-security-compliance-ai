package com.psc.core.audit.internal.restore;

import java.io.IOException;
import java.time.Instant;

/**
 * Where the facts of a restore come from (ADR-0017 amendment 2 points 3-5): the restore point R,
 * the restore event time and the target cluster. Increment B adds the AWS adapter, which derives
 * them from validated CloudTrail and RDS evidence; the local implementation reads a file and marks
 * every fact unverified, so a local restore can never pass the verifier cleanly. {@code sha256} is
 * the hash of the evidence as collected, recorded in the record body (review A2a M4).
 */
public interface RestoreEvidence {

  /** The facts of one restore; {@code verified} is false unless they come from AWS evidence. */
  record Evidence(
      Instant restorePoint,
      Instant restoreEventTime,
      String targetCluster,
      String reference,
      String incident,
      String summary,
      String sha256,
      boolean verified) {}

  Evidence collect() throws IOException;
}
