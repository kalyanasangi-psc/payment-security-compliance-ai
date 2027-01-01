package com.psc.core.evidence;

import java.util.UUID;

/**
 * Port for the assessment module: how much of what an assessment version needs is there
 * (FR-COV-02). Counted in the database from the evidence plan, the requirement statuses, the
 * catalogue and the recorded interviews and observations; tenant-scoped (RLS).
 */
public interface EvidenceCoverage {

  /**
   * Null means that it is not known yet, which is something else than none: nothing is planned
   * before the planning begins.
   *
   * @param requiredEvidence planned entries
   * @param collectedEvidence those with accepted, current evidence for their own definition: it
   *     answers a request for the definition, a person recorded answers of the definition about it,
   *     or it was accepted for the definition from a linked assessment. Evidence without such a
   *     link, and an entry without a definition, do not count. Nor does evidence older than the
   *     validity that the entry states
   * @param validatedEvidence collected ones whose requirement has sufficient evidence
   * @param requiredTests requirements that need a security test
   * @param completedTests those with every test done
   * @param blockedTests those with a test that cannot be done
   * @param requiredInterviews planned testing procedures that the catalogue wants an interview for
   * @param heldInterviews those with a recorded interview that was neither replaced nor withdrawn
   *     and is not older than the validity that the plan states
   * @param requiredObservations the same for an observation
   * @param madeObservations those with a recorded observation
   * @param requiredSpecialistReviews planned entries that a person has to review
   */
  record Counters(
      Integer requiredEvidence,
      Integer collectedEvidence,
      Integer validatedEvidence,
      Integer requiredTests,
      Integer completedTests,
      Integer blockedTests,
      Integer requiredInterviews,
      Integer heldInterviews,
      Integer requiredObservations,
      Integer madeObservations,
      Integer requiredSpecialistReviews) {}

  Counters counters(UUID versionId);
}
