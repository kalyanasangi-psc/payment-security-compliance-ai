package com.psc.core.assessors;

import java.util.UUID;

/**
 * The register of qualified assessors, for the admin listener (ADR-0034 §7). Recording happens only
 * for a request a second operator approved; the database functions of V40 check that again.
 */
public interface AssessorQualifications {

  /** Whether there is such a person and such a standard. */
  boolean subjectExists(UUID userId, String packId);

  /** Inside the approval's admin transaction; closes the request. Returns the qualification. */
  UUID record(UUID requestId, UUID approvedBy, String rationale);

  /** Takes a qualification away at once; false when there is none that still stands. */
  boolean withdraw(UUID qualificationId, UUID operatorId, String reason);
}
