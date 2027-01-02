package com.psc.core.identityaccess;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Work in the name of a person who is not signed in: only for an assessment this person had Core
 * lead (ADR-0025 amendment 9), and only by the orchestration module (ArchUnit).
 */
public interface PersonInAbsence {

  /**
   * Runs {@code work} as the person who switched the assessment to AI-led, with the membership,
   * roles and products they have now. The tenant and the person come from the row the lease is
   * for, never from the caller.
   *
   * @param notAllowed runs instead, in the tenant but without a user, if the person lost the
   *     membership or one of the rights the work needs
   * @return empty, without running either, if the lease is not held or the company is not active
   * @throws IllegalStateException inside an open transaction, whose tenant could not change
   */
  <T> Optional<T> call(UUID versionId, UUID lease, Supplier<T> work, Supplier<T> notAllowed);
}
