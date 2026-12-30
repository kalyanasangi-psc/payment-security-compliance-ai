package com.psc.core.evidence;

import java.util.Optional;
import java.util.UUID;

/**
 * Port implemented by the testing module: which security test a file is the result of (ADR-0010
 * amendment 17). Trust, method and source never come from the testing service.
 */
public interface TestOrigins {

  /** The origin of a job of the bound tenant that handed in a result. */
  Optional<CollectionOrigins.Origin> of(UUID jobId);

  /**
   * Before the requirements of the job's file are locked: takes the lock that every change of the
   * testing states takes first, so that the two never wait for each other.
   */
  void beforeSettling(UUID jobId);

  /** The check of the job's file ended, in the transaction that ended it. */
  void settled(UUID jobId);
}
