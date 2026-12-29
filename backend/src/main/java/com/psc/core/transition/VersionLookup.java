package com.psc.core.transition;

import java.util.Optional;
import java.util.UUID;

/**
 * Port implemented by the assessment module: the assessment version a transition applies to. Reads
 * are tenant-scoped (RLS); callers also check the product scope of the membership.
 */
public interface VersionLookup {

  /** The facts about a version that guards and transitions need. */
  record VersionContext(
      UUID assessmentId,
      UUID versionId,
      int versionNo,
      UUID productId,
      String lifecycleState,
      boolean immutable,
      UUID packVersionId,
      String rulesRuntime,
      long rowVersion) {}

  /** The current (latest) version of an assessment. */
  Optional<VersionContext> current(UUID assessmentId);

  Optional<VersionContext> byId(UUID versionId);

  /**
   * Share-locks the version row and returns whether it is closed. Callers that also lock rows of
   * the version (statuses, review tasks) take this lock first, so every path locks in the same
   * order: version, then its rows.
   */
  boolean lockShared(UUID versionId);

  /**
   * Locks the version row against every {@link #lockShared} until the transaction ends, and returns
   * whether it is closed. For changes of facts that decisions rest on: a decision either sees the
   * change or was made before it.
   */
  boolean lockForFacts(UUID versionId);
}
