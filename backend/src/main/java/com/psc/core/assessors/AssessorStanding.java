package com.psc.core.assessors;

import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.LocalDate;
import java.util.UUID;

/** Whether the signed-in outside assessor may sign off an assessment version. */
public interface AssessorStanding {

  /**
   * What a sign-off rests on.
   *
   * @param sample the qualification is an invented one, for a sample standard
   */
  record Standing(
      UUID qualificationId,
      String qualification,
      LocalDate verifiedUntil,
      boolean sample,
      UUID declarationId) {}

  /**
   * The standing of the signed-in person, or a refusal that names what is missing. The caller holds
   * the version's lock ({@code lockForFacts}), so that no result changes until the end.
   */
  Standing require(VersionContext version);
}
