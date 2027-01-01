package com.psc.core.assessment.internal;

import static com.psc.core.shared.security.Role.COMPLIANCE_MANAGER;
import static com.psc.core.shared.security.Role.EXTERNAL_ASSESSOR;
import static com.psc.core.shared.security.Role.INTERNAL_ASSESSOR;
import static com.psc.core.shared.security.Role.ORG_ADMIN;
import static com.psc.core.shared.security.Role.PRODUCT_OWNER;

import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.Role;
import com.psc.core.transition.AssessmentTransitions;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Decisions on assessment-level reviews: profile confirmation (read by the lifecycle predicate),
 * scope exclusions, pack advisories (acknowledged; the advisory still blocks completion) and new
 * versions / migrations (tenant-wide deciders only).
 */
@Component
class AssessmentReviewOutcomes implements ReviewOutcomes {

  private static final Map<ReviewKind, Set<Role>> DECIDERS =
      Map.of(
          ReviewKind.PROFILE_CONFIRMATION,
          Set.of(PRODUCT_OWNER, COMPLIANCE_MANAGER, ORG_ADMIN),
          ReviewKind.SCOPE_APPROVAL,
          Set.of(COMPLIANCE_MANAGER, INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR),
          ReviewKind.CHANGE_CONFIRMATION,
          Set.of(COMPLIANCE_MANAGER, INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR),
          ReviewKind.PACK_ADVISORY_REVIEW,
          Set.of(COMPLIANCE_MANAGER, ORG_ADMIN),
          ReviewKind.MIGRATION_APPROVAL,
          Set.of(COMPLIANCE_MANAGER, ORG_ADMIN));

  private final AssessmentService assessments;
  private final AssessmentTransitions transitions;

  AssessmentReviewOutcomes(AssessmentService assessments, AssessmentTransitions transitions) {
    this.assessments = assessments;
    this.transitions = transitions;
  }

  @Override
  public Set<ReviewKind> kinds() {
    return DECIDERS.keySet();
  }

  @Override
  public Set<Role> deciders(ReviewKind kind) {
    return DECIDERS.getOrDefault(kind, Set.of());
  }

  @Override
  public boolean tenantWideOnly(ReviewKind kind) {
    return kind == ReviewKind.MIGRATION_APPROVAL;
  }

  @Override
  public Set<UUID> conflicted(ReviewTasks.Task task) {
    return assessments.conflicted(task);
  }

  @Override
  public Subject describe(ReviewTasks.Task task) {
    return assessments.describe(task);
  }

  @Override
  public void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy) {
    switch (task.kind()) {
      case SCOPE_APPROVAL ->
          transitions.decide(
              task.versionId(), UUID.fromString(task.subjectRef()), task.reviewId(), approve);
      case MIGRATION_APPROVAL -> {
        if (approve) {
          assessments.createApprovedVersion(task, decidedBy);
        }
      }
      case PROFILE_CONFIRMATION -> {
        if (approve) {
          assessments.fixProfile(task, decidedBy);
        }
      }
      case CHANGE_CONFIRMATION -> {
        if (approve) {
          assessments.requireStillSupported(task);
        }
      }
      case PACK_ADVISORY_REVIEW -> {
        // The decision itself is the record; lifecycle predicates and completion read it.
      }
      default -> throw new IllegalStateException("not an assessment review kind: " + task.kind());
    }
  }
}
