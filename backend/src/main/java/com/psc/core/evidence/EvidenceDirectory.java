package com.psc.core.evidence;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Which accepted evidence an assessment version has, for other modules: names, checksums and dates,
 * never content. Tenant-scoped (RLS); callers check the product and who may see it.
 */
public interface EvidenceDirectory {

  /**
   * The current version of a piece of evidence, mapped to one requirement.
   *
   * @param receivedAt when it was handed in, which is before it was checked and accepted
   * @param read somebody recorded what it shows for this requirement
   * @param answeredAgain an answer about it took the place of an earlier one
   */
  record Item(
      String requirementId,
      UUID evidenceId,
      int evidenceVersion,
      String fileName,
      String trustLevel,
      String sha256,
      UUID contributedBy,
      OffsetDateTime receivedAt,
      boolean read,
      boolean answeredAgain) {}

  /** By requirement, latest first. */
  List<Item> accepted(UUID versionId);
}
