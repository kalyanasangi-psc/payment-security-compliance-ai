package com.psc.core.review;

import com.psc.core.shared.security.Role;
import java.util.Set;
import java.util.UUID;

/**
 * Implemented by the module that owns a review subject. The review module checks role eligibility,
 * step-up, If-Match and that the decider did not request the task; the owner applies the decision
 * in the same transaction, may add conflicted users (SoD, FR-IAM-05) and may refuse an approval
 * that its guards do not allow (by throwing an {@code ApiException}).
 */
public interface ReviewOutcomes {

  /** Kinds this implementation decides. Each kind has exactly one implementation. */
  Set<ReviewKind> kinds();

  /** Roles that may decide (and self-assign) tasks of this kind. */
  Set<Role> deciders(ReviewKind kind);

  /** Users besides the requester who may not decide this task (SoD). */
  default Set<UUID> conflicted(ReviewTasks.Task task) {
    return Set.of();
  }

  /** Whether a tenant-wide membership is required to decide (for example migrations). */
  default boolean tenantWideOnly(ReviewKind kind) {
    return false;
  }

  /** Applies an approve or reject decision; refuses with an {@code ApiException} if not allowed. */
  void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy);
}
