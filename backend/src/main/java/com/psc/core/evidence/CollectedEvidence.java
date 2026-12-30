package com.psc.core.evidence;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * For the connections module: evidence the platform collects itself. It becomes evidence through
 * the same scan, parser and DLP as a file somebody uploads (ADR-0010 amendment 19).
 */
public interface CollectedEvidence {

  /** The product and environment of an assessment whose current version is open. */
  record Target(UUID productId, boolean closed) {}

  /** The assessment as the bound tenant sees it, without a check of who asks. */
  Optional<Target> target(UUID assessmentId);

  /** Those of the requirements that the assessment does not assess. */
  Set<String> notAssessed(UUID assessmentId, List<String> requirementIds);

  /** Those of the requirements for which the pack accepts nothing from this provider. */
  Set<String> notAccepted(UUID assessmentId, List<String> requirementIds, String provider);

  /**
   * @param securityTest the job is a security test, not a collection
   * @param requestedBy who answers for the collection and so cannot judge its evidence
   * @param replacesEvidenceId the evidence this becomes the next version of, or null; if that
   *     belongs to an earlier version of the assessment, this becomes new evidence
   */
  record Result(
      UUID jobId,
      boolean securityTest,
      UUID assessmentId,
      List<String> requirementIds,
      UUID requestedBy,
      String fileName,
      long sizeBytes,
      UUID replacesEvidenceId) {

    public Result {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /**
   * Announces the job's file and returns the fields of the form it is to be posted with; again for
   * the same job as long as its file has not arrived.
   */
  Map<String, String> announce(Result result);

  /** Whether the job's file was announced and has not arrived. */
  boolean awaited(UUID jobId);

  /** The same for the result of a security test. */
  boolean testAwaited(UUID jobId);

  /** Whether the evidence still is what a file with this checksum would make it. */
  boolean unchanged(UUID evidenceId, UUID assessmentId, List<String> requirementIds, String sha256);
}
