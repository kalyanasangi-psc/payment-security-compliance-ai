package com.psc.core.review.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.review.internal.persistence.ReviewStore;
import com.psc.core.shared.persistence.Outbox;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link ReviewTasks}: raising and querying tasks inside the caller's transaction. */
@Service
class ReviewService implements ReviewTasks {

  private final ReviewStore store;
  private final Outbox outbox;
  private final AuditLog audit;
  private final Duration due;

  ReviewService(
      ReviewStore store,
      Outbox outbox,
      AuditLog audit,
      @Value("${psc.reviews.due:P7D}") Duration due) {
    this.store = store;
    this.outbox = outbox;
    this.audit = audit;
    this.due = due;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public UUID raise(NewTask task) {
    Optional<Task> live = store.liveTask(task.versionId(), task.kind(), task.subjectRef());
    if (live.isPresent()) {
      // A new request on the same subject replaces the live one, so reviewers always see the
      // latest proposal (re-review N4).
      store.cancel(task.versionId(), task.kind(), task.subjectRef());
    }
    UUID id = store.insert(task, due);
    outbox.append(
        "review.created",
        "review_task",
        id.toString(),
        List.of(task.assessmentId().toString(), task.versionId().toString()));
    audit.record(
        "raiseReviewTask",
        AuditOutcome.SUCCESS,
        "review_task",
        id.toString(),
        Map.of(
            "kind", task.kind().code(),
            "subjectType", task.subjectType(),
            "subjectRef", task.subjectRef(),
            "versionId", task.versionId().toString(),
            "replaces", live.map(t -> t.reviewId().toString()).orElse("none")));
    return id;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<LiveTask> live(UUID versionId) {
    return store.live(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Task> liveTask(UUID versionId, ReviewKind kind, String subjectRef) {
    return store.liveTask(versionId, kind, subjectRef);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void renew(UUID versionId, ReviewKind kind, String subjectRef) {
    store.renew(versionId, kind, subjectRef);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<String> latestDecision(UUID versionId, ReviewKind kind, String subjectRef) {
    return store.latestDecision(versionId, kind, subjectRef);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Decided> latestDecisions(UUID versionId, ReviewKind kind) {
    return store.latestDecisions(versionId, kind);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public int cancelLive(UUID versionId) {
    return store.cancelLive(versionId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockLive(UUID versionId, ReviewKind kind) {
    store.lockLive(versionId, kind);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public int cancel(UUID versionId, ReviewKind kind, String subjectRef) {
    return store.cancel(versionId, kind, subjectRef);
  }
}
