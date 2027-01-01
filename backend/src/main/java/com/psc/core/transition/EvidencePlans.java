package com.psc.core.transition;

import java.util.List;
import java.util.UUID;

/**
 * Port: the evidence plan of an assessment version (FR-EVP-01), implemented by the evidence module.
 * Inside the transaction of the change, after the lock of the version row and before the lock of
 * any requirement ({@link #prepare}) or after it ({@link #reconcile}).
 */
public interface EvidencePlans {

  /**
   * Makes the plan of a version that is in planning or past it and never had one: an assessment
   * from before the plans. Otherwise nothing, so that a missing entry stays visible.
   */
  void prepare(UUID versionId);

  /**
   * Brings the plan in line with the pinned pack and the present applicability: adds what is
   * missing, cancels the entries of requirements approved as not applicable, and restores them when
   * that ends. Nothing before planning. Doing it again changes nothing.
   */
  void reconcile(UUID versionId);

  /**
   * What the pinned catalogue asks for and the plan does not hold: testing procedures, or the
   * requirement where none is concerned. Empty for a version that was never planned.
   */
  List<String> missing(UUID versionId);
}
