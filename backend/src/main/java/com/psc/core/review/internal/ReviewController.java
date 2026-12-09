package com.psc.core.review.internal;

import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Cursors;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Review queue endpoints (FR-REV-01/03). */
@RestController
@RequestMapping("/api/v1/reviews")
class ReviewController {

  /** Body of decideReview. */
  record Decision(
      @NotNull @Pattern(regexp = "approve|reject|request_changes") String decision,
      @Size(max = 4000) String rationale) {}

  /** Body of assignReviewTask. */
  record Assignment(@NotNull UUID assigneeUserId) {}

  /** Page of review tasks. */
  record TaskPage(List<ReviewDecisions.TaskView> items, String nextCursor) {}

  private final ReviewDecisions decisions;
  private final Idempotency idempotency;
  private final Bodies bodies;

  ReviewController(ReviewDecisions decisions, Idempotency idempotency, Bodies bodies) {
    this.decisions = decisions;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping
  @Authz("listMyReviewTasks")
  @Transactional(readOnly = true)
  public TaskPage listMyReviewTasks(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    int size = Cursors.limit(limit);
    OffsetDateTime afterDue = null;
    UUID afterId = null;
    String decoded = Cursors.decode(cursor).orElse(null);
    if (decoded != null) {
      String[] parts = decoded.split("\\|", 2);
      if (parts.length != 2) {
        throw ApiException.badRequest("INVALID_CURSOR", "The cursor is not valid");
      }
      try {
        afterDue = OffsetDateTime.parse(parts[0]);
        afterId = UUID.fromString(parts[1]);
      } catch (DateTimeParseException | IllegalArgumentException e) {
        throw ApiException.badRequest("INVALID_CURSOR", "The cursor is not valid");
      }
    }
    List<ReviewDecisions.TaskView> rows =
        decisions.queue(afterDue, afterId, size + 1).stream().map(decisions::view).toList();
    if (rows.size() > size) {
      ReviewDecisions.TaskView last = rows.get(size - 1);
      return new TaskPage(
          rows.subList(0, size), Cursors.encode(last.dueAt() + "|" + last.reviewId()));
    }
    return new TaskPage(rows, null);
  }

  @PostMapping("/{reviewId}/assignment")
  @Authz("assignReviewTask")
  @Transactional
  public ResponseEntity<Object> assignReviewTask(
      @PathVariable UUID reviewId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    Assignment body = bodies.bind(raw, Assignment.class);
    return idempotency.execute(
        "assignReviewTask:" + reviewId,
        key,
        raw,
        HttpStatus.OK,
        () -> decisions.assign(reviewId, body.assigneeUserId(), ifMatch));
  }

  @PostMapping("/{reviewId}/decision")
  @Authz("decideReview")
  @Transactional
  public ResponseEntity<Object> decideReview(
      @PathVariable UUID reviewId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp,
      @RequestBody JsonNode raw) {
    Decision body = bodies.bind(raw, Decision.class);
    return idempotency.execute(
        "decideReview:" + reviewId,
        key,
        raw,
        HttpStatus.OK,
        () -> decisions.decide(reviewId, body.decision(), body.rationale(), ifMatch, raw, stepUp));
  }
}
