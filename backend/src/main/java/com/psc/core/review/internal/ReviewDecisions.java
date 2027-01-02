package com.psc.core.review.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.Members;
import com.psc.core.identityaccess.Members.Member;
import com.psc.core.identityaccess.StepUp;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.review.internal.persistence.ReviewStore;
import com.psc.core.review.internal.persistence.ReviewStore.Row;
import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Reasons;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.VersionLookup;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Queue, assignment and decisions (FR-REV-01/03, FR-IAM-05). The module owning a task's subject
 * applies the decision through its {@link ReviewOutcomes}; this class enforces eligibility, SoD,
 * If-Match and step-up first.
 */
@Service
class ReviewDecisions {

  /** API view of a task ({@code ReviewTask}). */
  record TaskView(
      UUID reviewId,
      String kind,
      String subjectRef,
      String status,
      UUID assessmentId,
      UUID assigneeUserId,
      OffsetDateTime createdAt,
      OffsetDateTime dueAt,
      OffsetDateTime expiresAt,
      boolean overdue,
      String etag,
      String assessmentName,
      UUID organizationId,
      String subject) {}

  /** What a reviewer wrote when asking for changes. */
  record CommentView(String text, String writtenBy, OffsetDateTime writtenAt) {}

  /** What a reviewer needs to decide ({@code ReviewDetail}). */
  record DetailView(
      TaskView task,
      String title,
      List<ReviewOutcomes.Detail> details,
      String requestedBy,
      boolean requestedByMe,
      boolean systemRaised,
      boolean assignedToMe,
      UUID myUserId,
      String refusal,
      String decision,
      String comment,
      String decidedBy,
      OffsetDateTime decidedAt,
      List<CommentView> requestedChanges) {

    DetailView {
      requestedChanges = List.copyOf(requestedChanges);
      details = List.copyOf(details);
    }
  }

  static final Set<Role> ASSIGNERS = Set.of(Role.ORG_ADMIN, Role.COMPLIANCE_MANAGER);

  private final ReviewStore store;
  private final Map<ReviewKind, ReviewOutcomes> outcomes;
  private final Members members;
  private final StepUp stepUp;
  private final Outbox outbox;
  private final AuditLog audit;
  private final JsonMapper json;
  private final Duration lease;
  private final Guardrails guardrails;
  private final VersionLookup versions;

  ReviewDecisions(
      ReviewStore store,
      List<ReviewOutcomes> outcomeHandlers,
      Members members,
      StepUp stepUp,
      Outbox outbox,
      AuditLog audit,
      JsonMapper json,
      Guardrails guardrails,
      VersionLookup versions,
      @Value("${psc.reviews.assignment-lease:PT72H}") Duration lease) {
    this.store = store;
    this.outcomes = new EnumMap<>(ReviewKind.class);
    for (ReviewOutcomes handler : outcomeHandlers) {
      for (ReviewKind kind : handler.kinds()) {
        if (outcomes.put(kind, handler) != null) {
          throw new IllegalStateException("two review outcome handlers for " + kind);
        }
      }
    }
    this.members = members;
    this.stepUp = stepUp;
    this.outbox = outbox;
    this.audit = audit;
    this.json = json;
    this.lease = lease;
    this.guardrails = guardrails;
    this.versions = versions;
  }

  static String etag(Row row) {
    return "\"rt-" + row.rowVersion() + "\"";
  }

  TaskView view(Row row) {
    return new TaskView(
        row.id(),
        row.kind().code(),
        row.subjectRef(),
        row.status(),
        row.assessmentId(),
        row.assigneeId(),
        row.createdAt(),
        row.dueAt(),
        row.expiresAt(),
        row.overdue(),
        etag(row),
        row.assessmentName(),
        row.organizationId(),
        // Ids of the subject itself (a decision or version id) mean nothing to a reader.
        "requirement".equals(row.subjectType())
            ? row.subjectRef()
            : json.readTree(row.payload()).path("componentRef").asString(null));
  }

  /** One task with what is decided, visible to everybody who may decide something (404 outside). */
  @Transactional(propagation = Propagation.MANDATORY)
  DetailView detail(UUID reviewId) {
    Member me = me();
    Row row = visible(reviewId, me);
    ReviewOutcomes handler = outcomes.get(row.kind());
    ReviewOutcomes.Subject subject =
        handler == null ? new ReviewOutcomes.Subject(null, List.of()) : handler.describe(task(row));
    List<ReviewStore.Comment> comments = store.comments(row.id());
    Set<UUID> people = new HashSet<>();
    comments.forEach(c -> people.add(c.writtenBy()));
    people.add(row.requestedBy());
    people.add(row.decidedBy());
    people.remove(null);
    Map<UUID, String> emails = members.emails(people);
    return new DetailView(
        view(row),
        subject.title(),
        subject.details(),
        emails.get(row.requestedBy()),
        me.userId().equals(row.requestedBy()),
        row.requestedBy() == null,
        me.userId().equals(row.assigneeId()),
        me.userId(),
        refusal(me, row).map(Refusal::name).orElse(null),
        row.decision(),
        row.rationale(),
        emails.get(row.decidedBy()),
        row.decidedAt(),
        comments.stream()
            .map(c -> new CommentView(c.text(), emails.get(c.writtenBy()), c.writtenAt()))
            .toList());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  List<Row> queue(OffsetDateTime afterDue, UUID afterId, int limit) {
    Member me = me();
    List<String> kinds = new ArrayList<>();
    for (Map.Entry<ReviewKind, ReviewOutcomes> e : outcomes.entrySet()) {
      ReviewOutcomes handler = e.getValue();
      if (hasAny(me, handler.deciders(e.getKey()))
          && (me.tenantWide() || !handler.tenantWideOnly(e.getKey()))) {
        kinds.add(e.getKey().code());
      }
    }
    return store.queue(
        me.userId(),
        kinds,
        me.tenantWide(),
        List.copyOf(me.productIds()),
        List.copyOf(me.assessmentIds()),
        afterDue,
        afterId,
        limit);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  TaskView assign(UUID reviewId, UUID assigneeId, String ifMatch) {
    Member caller = me();
    Row row = visible(reviewId, caller);
    requireEtag(row, ifMatch);
    requireLive(row);
    boolean assigner = caller.tenantWide() && hasAny(caller, ASSIGNERS);
    boolean selfClaim =
        assigneeId.equals(caller.userId())
            && (row.assigneeId() == null || row.assigneeId().equals(caller.userId()));
    // Only a tenant-wide administrator assigns others or takes over an assigned task (review L4).
    if (!selfClaim && !assigner) {
      throw ApiException.forbidden(
          "NOT_ELIGIBLE", "Only a tenant-wide administrator may assign or reassign reviewers");
    }
    Member assignee =
        members
            .activeMember(assigneeId)
            .orElseThrow(() ->
                ApiException.badRequest(
                    "INVALID_ASSIGNEE", "The assignee is not an active member"));
    requireEligible(assignee, row, "assignReviewTask");
    if (!store.assign(row.id(), row.rowVersion(), assignee.userId(), lease)) {
      throw preconditionFailed();
    }
    audit.record(
        "assignReviewTask",
        AuditOutcome.SUCCESS,
        "review_task",
        row.id().toString(),
        Map.of(
            "assignee", assigneeId.toString(),
            "previousAssignee", row.assigneeId() == null ? "none" : row.assigneeId().toString(),
            "kind", row.kind().code()));
    return view(store.find(row.id()).orElseThrow());
  }

  /**
   * Decides a task: {@code approve}, {@code reject} or {@code request_changes} (which returns the
   * task to the queue with the comment).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> decide(
      UUID reviewId,
      String decision,
      String rationale,
      String ifMatch,
      JsonNode raw,
      String assertion) {
    Member me = me();
    Row seen = visible(reviewId, me);
    // Lock order everywhere: version first, then its rows (re-review N1).
    versions.lockShared(seen.versionId());
    Row row = lockVisible(reviewId, me);
    requireEtag(row, ifMatch);
    requireLive(row);
    if (row.assigneeId() != null && !row.assigneeId().equals(me.userId())) {
      throw assignedToOther();
    }
    if (row.assigneeId() != null && !row.expiresAt().isAfter(java.time.OffsetDateTime.now())) {
      throw assignmentExpired();
    }
    requireEligible(me, row, "decideReview");
    if (!"approve".equals(decision) || outcomes.get(row.kind()).approvalNeedsReason(task(row))) {
      Reasons.require(rationale); // before the passkey approval is used up (FR-REV-04)
    }
    List<Map<String, String>> wording = guardrails.freeText(rationale);
    if (!wording.isEmpty()) {
      throw ApiException.rejected("Rejected by compliance guardrails", wording);
    }
    Map<String, Object> bound = new java.util.LinkedHashMap<>();
    bound.put("ifMatch", ifMatch);
    bound.put("request", raw);
    Map<String, String> details = new HashMap<>();
    // Step-up covers the request and the task state it applies to (If-Match), review L2.
    details.putAll(
        stepUp.verify("decideReview", "review_task", reviewId.toString(), bound, assertion));
    if (rationale != null && !rationale.isBlank()) {
      // The comment's digest and length are recorded (review L3). The insert-only audit trail
      // keeps no free text until DLP screens it (increment 1.5; re-review N3).
      details.put("rationaleSha256", sha256(rationale));
      details.put("rationaleLength", Integer.toString(rationale.length()));
    }
    details.put("kind", row.kind().code());
    details.put("decision", decision);
    details.put("subjectRef", row.subjectRef());
    if ("request_changes".equals(decision)) {
      if (!store.returnToQueue(row.id(), row.rowVersion(), rationale)) {
        throw preconditionFailed();
      }
      store.addComment(row.id(), rationale, me.userId());
    } else {
      boolean approve = "approve".equals(decision);
      boolean done;
      try {
        done =
            store.decide(
                row.id(), row.rowVersion(), approve ? "approve" : "reject", rationale, me.userId());
      } catch (DataAccessException e) {
        // The database looks again, by its own clock.
        throw switch (DatabaseRefusals.reason(e).orElseThrow(() -> e)) {
          case "review_assignment_expired" -> assignmentExpired();
          case "review_assigned_to_other" -> assignedToOther();
          default -> e;
        };
      }
      if (!done) {
        throw preconditionFailed();
      }
      outcomes.get(row.kind()).apply(task(row), approve, rationale, me.userId());
      outbox.append(
          "review.decided",
          "review_task",
          row.id().toString(),
          List.of(row.assessmentId().toString(), row.versionId().toString()));
    }
    audit.record("decideReview", AuditOutcome.SUCCESS, "review_task", row.id().toString(), details);
    return Map.of("recordedAt", OffsetDateTime.now());
  }

  private ReviewTasks.Task task(Row row) {
    return new ReviewTasks.Task(
        row.id(),
        row.assessmentId(),
        row.versionId(),
        row.kind(),
        row.subjectType(),
        row.subjectRef(),
        row.requestedBy(),
        json.readTree(row.payload()));
  }

  private void requireEligible(Member member, Row row, String action) {
    Optional<Refusal> refusal = refusal(member, row);
    if (refusal.isEmpty()) {
      return;
    }
    if (refusal.get() == Refusal.SOD_VIOLATION) {
      audit.recordIndependently(
          action,
          AuditOutcome.DENIED,
          "review_task",
          row.id().toString(),
          Map.of("reason", "sod_violation", "user", member.userId().toString()));
    }
    throw ApiException.forbidden(refusal.get().name(), refusal.get().message);
  }

  /** Whether the member could decide the task, whoever is signed in. */
  @Transactional(propagation = Propagation.MANDATORY)
  boolean mayDecide(Member member, Row row) {
    return refusal(member, row).isEmpty();
  }

  /** The members whose role and products fit the task; {@link #mayDecide} still applies. */
  @Transactional(propagation = Propagation.MANDATORY)
  List<UUID> candidates(Row row) {
    ReviewOutcomes handler = outcomes.get(row.kind());
    return handler == null
        ? List.of()
        : members
            .activeContacts(row.productId(), row.assessmentId(), handler.deciders(row.kind()))
            .stream()
            .map(c -> c.member().userId())
            .toList();
  }

  /** Why somebody may not decide a task. */
  private enum Refusal {
    NOT_ELIGIBLE("The reviewer may not decide this task"),
    SOD_VIOLATION("The reviewer requested or contributed to the reviewed subject");

    private final String message;

    Refusal(String message) {
      this.message = message;
    }
  }

  private Optional<Refusal> refusal(Member member, Row row) {
    ReviewOutcomes handler = outcomes.get(row.kind());
    if (handler == null) {
      return Optional.of(Refusal.NOT_ELIGIBLE);
    }
    if (member.userId().equals(row.requestedBy())
        || handler.conflicted(task(row)).contains(member.userId())) {
      return Optional.of(Refusal.SOD_VIOLATION);
    }
    if (!hasAny(member, handler.deciders(row.kind()))
        || (handler.tenantWideOnly(row.kind()) && !member.tenantWide())
        || !sees(member, row)) {
      return Optional.of(Refusal.NOT_ELIGIBLE);
    }
    return Optional.empty();
  }

  private Member me() {
    return Member.of(TenantContextHolder.require());
  }

  private boolean sees(Member member, Row row) {
    return member.canAccess(row.productId(), row.assessmentId())
        && (member.assessmentIds().isEmpty()
            || !json.readTree(row.payload())
                .path(ReviewTasks.NOT_FOR_SINGLE_ASSESSMENTS)
                .asBoolean(false));
  }

  private Row visible(UUID reviewId, Member me) {
    Row row = store.find(reviewId).orElseThrow(ApiException::notFound);
    if (!sees(me, row)) {
      throw ApiException.notFound();
    }
    return row;
  }

  private Row lockVisible(UUID reviewId, Member me) {
    Row row = store.lock(reviewId).orElseThrow(ApiException::notFound);
    if (!sees(me, row)) {
      throw ApiException.notFound();
    }
    return row;
  }

  private static void requireEtag(Row row, String ifMatch) {
    if (ifMatch == null || !ifMatch.equals(etag(row))) {
      throw preconditionFailed();
    }
  }

  private static ApiException assignedToOther() {
    return ApiException.conflict(
        "REVIEW_ASSIGNED_TO_OTHER", "The task is assigned to another reviewer");
  }

  private static ApiException assignmentExpired() {
    return ApiException.conflict(
        "REVIEW_ASSIGNMENT_EXPIRED",
        "The time for this task has run out; take the task again to decide it");
  }

  private static void requireLive(Row row) {
    if (!row.live()) {
      throw ApiException.conflict("REVIEW_CLOSED", "The review task is no longer open");
    }
  }

  private static boolean hasAny(Member member, Set<Role> roles) {
    return member.roles().stream().anyMatch(roles::contains);
  }

  private static String sha256(String text) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static ApiException preconditionFailed() {
    return new ApiException(
        HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED", "The resource has changed");
  }
}
