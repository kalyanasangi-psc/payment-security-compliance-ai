package com.psc.core.review;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Public API of the review module: raise and query review tasks in the active tenant. */
public interface ReviewTasks {

  /**
   * With {@code true} in a task's payload: somebody limited to single assessments neither sees nor
   * decides the task, because they do not see its subject.
   */
  String NOT_FOR_SINGLE_ASSESSMENTS = "notForSingleAssessments";

  /**
   * A task to raise.
   *
   * @param requestedBy user who asked for the decision; may not decide it (null: system-raised)
   * @param payload subject-specific data the deciding module needs (ids, codes and text that passed
   *     the free-text guard)
   */
  record NewTask(
      UUID assessmentId,
      UUID versionId,
      UUID productId,
      ReviewKind kind,
      String subjectType,
      String subjectRef,
      UUID requestedBy,
      Map<String, Object> payload) {

    public NewTask {
      payload = Map.copyOf(payload);
    }
  }

  /** A task as seen by the module that applies its decision. */
  record Task(
      UUID reviewId,
      UUID assessmentId,
      UUID versionId,
      ReviewKind kind,
      String subjectType,
      String subjectRef,
      UUID requestedBy,
      JsonNode payload) {}

  /** A live (open or assigned) task, for blocking lists. */
  record LiveTask(UUID reviewId, ReviewKind kind, String subjectRef) {}

  /**
   * Raises a task inside the caller's transaction, or returns the id of the live task for the same
   * version, kind and subject (one live task per subject).
   */
  UUID raise(NewTask task);

  /** Open and assigned tasks of a version. */
  List<LiveTask> live(UUID versionId);

  /** The live task on a subject with what it asks. */
  Optional<Task> liveTask(UUID versionId, ReviewKind kind, String subjectRef);

  /**
   * What the live tasks of this kind rest on changed: whoever has one open must look again, because
   * their decision names the state they saw ({@code If-Match}).
   *
   * @param subjectRef only the task on this subject; null for all
   */
  void renew(UUID versionId, ReviewKind kind, String subjectRef);

  /** The latest decision ("approve" or "reject") on a subject, if any. */
  Optional<String> latestDecision(UUID versionId, ReviewKind kind, String subjectRef);

  /** What was decided last on a subject. */
  record Decided(
      String subjectType, String subjectRef, String decision, java.time.OffsetDateTime decidedAt) {}

  /** The latest decision on every subject of this kind that has one. */
  List<Decided> latestDecisions(UUID versionId, ReviewKind kind);

  /** Cancels the live tasks of a version (for example when the version is cancelled). */
  int cancelLive(UUID versionId);

  /**
   * Locks the live tasks of a kind until the transaction ends. Whoever decides a task locks it
   * before its subject, so whoever replaces a subject does the same.
   */
  void lockLive(UUID versionId, ReviewKind kind);

  /** Cancels the live task on a subject, if any (for example a superseded scope decision). */
  int cancel(UUID versionId, ReviewKind kind, String subjectRef);
}
