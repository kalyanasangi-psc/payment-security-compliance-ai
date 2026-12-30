package com.psc.core.testing.internal;

import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.Role;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The approval of a signed test plan by a third person (ADR-0022). */
@Component
class TestPlanReviewOutcomes implements ReviewOutcomes {

  private final TestPlanService plans;

  TestPlanReviewOutcomes(TestPlanService plans) {
    this.plans = plans;
  }

  @Override
  public Set<ReviewKind> kinds() {
    return Set.of(ReviewKind.TEST_PLAN_APPROVAL);
  }

  @Override
  public Set<Role> deciders(ReviewKind kind) {
    return Set.of(Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER);
  }

  @Override
  public Set<UUID> conflicted(ReviewTasks.Task task) {
    return plans.conflicted(task);
  }

  @Override
  public Subject describe(ReviewTasks.Task task) {
    return plans.describe(task);
  }

  @Override
  public void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy) {
    plans.decide(task, approve, decidedBy);
  }
}
