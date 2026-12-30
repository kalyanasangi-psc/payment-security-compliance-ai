package com.psc.core.assessors;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The register of qualified assessors, for the admin listener (ADR-0034 §7). Recording happens only
 * for a request a second operator approved; the database functions of V40 check that again.
 */
public interface AssessorQualifications {

  /** A recorded qualification, as operators see it. */
  record Recorded(
      UUID qualificationId,
      UUID userId,
      String packId,
      String qualification,
      boolean sample,
      LocalDate verifiedUntil,
      OffsetDateTime recordedAt,
      OffsetDateTime withdrawnAt) {}

  /** What is recorded for a person, for a standard or for both (null: any), the newest first. */
  List<Recorded> recorded(UUID userId, String packId);

  /** Why these operators cannot record it, or empty. */
  Optional<String> refusal(UUID userId, String packId, boolean sample, List<UUID> operators);

  /** Whether the text may stand in a report: no restricted words. */
  boolean mayBePrinted(String qualification);

  /** Inside the approval's admin transaction; closes the request. Returns the qualification. */
  UUID record(UUID requestId, UUID approvedBy, String rationale);

  /** Takes a qualification away at once; false when there is none that still stands. */
  boolean withdraw(UUID qualificationId, UUID operatorId, String reason);
}
