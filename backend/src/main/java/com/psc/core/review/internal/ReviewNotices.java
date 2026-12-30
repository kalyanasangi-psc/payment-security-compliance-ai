package com.psc.core.review.internal;

import com.psc.core.identityaccess.Members.Member;
import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource;
import com.psc.core.review.internal.persistence.ReviewStore;
import com.psc.core.review.internal.persistence.ReviewStore.Row;
import com.psc.core.shared.events.EventEnvelope;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Who is told about a review task: those who may decide it, and then who asked for it. */
@Component
class ReviewNotices implements NoticeSource {

  private final ReviewStore store;
  private final ReviewDecisions decisions;

  ReviewNotices(ReviewStore store, ReviewDecisions decisions) {
    this.store = store;
    this.decisions = decisions;
  }

  @Override
  public Set<String> subjectKinds() {
    return Set.of("review_task");
  }

  @Override
  public List<Notice> notices(EventEnvelope event) {
    Row row = store.find(UUID.fromString(event.subjectId())).orElse(null);
    if (row == null) {
      return List.of();
    }
    return switch (event.eventType()) {
      case "review.created" -> waiting(row, NoticeKind.REVIEW_WAITING);
      case "reminder.due_soon" -> waiting(row, NoticeKind.DUE_SOON);
      case "reminder.overdue" -> waiting(row, NoticeKind.OVERDUE);
      case "review.decided" ->
          "decided".equals(row.status())
                  && row.requestedBy() != null
                  && !row.requestedBy().equals(row.decidedBy())
              ? List.of(notice(row.requestedBy(), NoticeKind.REVIEW_DECIDED, row))
              : List.of();
      default -> List.of();
    };
  }

  private List<Notice> waiting(Row row, NoticeKind kind) {
    if (!row.live()) {
      return List.of();
    }
    if (row.assigneeId() != null) {
      return List.of(notice(row.assigneeId(), kind, row));
    }
    return decisions.candidates(row).stream().map(user -> notice(user, kind, row)).toList();
  }

  @Override
  public Set<UUID> current(Member member, NoticeKind kind, Set<UUID> subjectIds) {
    return store.findAll(subjectIds).stream()
        .filter(row ->
            kind == NoticeKind.REVIEW_DECIDED
                ? member.userId().equals(row.requestedBy())
                    && member.canAccess(row.productId(), row.assessmentId())
                : row.live()
                    && (row.assigneeId() == null || row.assigneeId().equals(member.userId()))
                    && decisions.mayDecide(member, row))
        .map(Row::id)
        .collect(Collectors.toSet());
  }

  private static Notice notice(UUID recipient, NoticeKind kind, Row row) {
    return new Notice(
        recipient,
        kind,
        row.id(),
        row.assessmentId(),
        row.productId(),
        "requirement".equals(row.subjectType()) ? row.subjectRef() : null);
  }
}
