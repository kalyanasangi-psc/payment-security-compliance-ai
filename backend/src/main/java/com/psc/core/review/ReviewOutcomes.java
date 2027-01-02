package com.psc.core.review;

import com.psc.core.shared.security.Role;
import java.util.List;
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

  /**
   * What is decided, in the words the reviewer needs: {@code details} are named values in order.
   */
  record Subject(String title, List<Detail> details) {

    public Subject {
      details = List.copyOf(details);
    }
  }

  /** One value; {@code value} is text a person wrote, a name, or a code of the API contract. */
  record Detail(String name, String value) {}

  /**
   * Describes the subject of a task whose product the caller may access. Text the AI wrote comes
   * with a detail {@code source} = {@code ai}, so that nobody takes it for a person's.
   */
  Subject describe(ReviewTasks.Task task);

  /**
   * Whether an approval of this task needs a written reason too; any other decision always does.
   */
  default boolean approvalNeedsReason(ReviewTasks.Task task) {
    return false;
  }

  /** Applies an approve or reject decision; refuses with an {@code ApiException} if not allowed. */
  void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy);
}
