package com.psc.core.reporting.internal;

import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.Role;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Decides whether a report becomes "customer reviewed": somebody of the customer who neither
 * created it nor asked for the review, with a passkey.
 */
@Component
class ReportReviewOutcomes implements ReviewOutcomes {

  private final ReportService reports;

  ReportReviewOutcomes(ReportService reports) {
    this.reports = reports;
  }

  @Override
  public Set<ReviewKind> kinds() {
    return Set.of(ReviewKind.REPORT_APPROVAL);
  }

  @Override
  public Set<Role> deciders(ReviewKind kind) {
    // An external assessor is not the customer; their review is a label of its own (M9, B-02).
    return Set.of(
        Role.COMPLIANCE_MANAGER, Role.SECURITY_MANAGER, Role.PRODUCT_OWNER, Role.INTERNAL_ASSESSOR);
  }

  @Override
  public Set<UUID> conflicted(ReviewTasks.Task task) {
    return Set.of(reports.createdBy(UUID.fromString(task.subjectRef())));
  }

  @Override
  public Subject describe(ReviewTasks.Task task) {
    return reports.describe(UUID.fromString(task.subjectRef()));
  }

  @Override
  public void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy) {
    if (approve) {
      reports.approve(UUID.fromString(task.subjectRef()), decidedBy);
    }
  }
}
