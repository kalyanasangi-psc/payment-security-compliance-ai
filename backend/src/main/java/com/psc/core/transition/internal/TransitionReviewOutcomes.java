package com.psc.core.transition.internal;

import static com.psc.core.shared.security.Role.COMPLIANCE_MANAGER;
import static com.psc.core.shared.security.Role.EXTERNAL_ASSESSOR;
import static com.psc.core.shared.security.Role.INTERNAL_ASSESSOR;
import static com.psc.core.shared.security.Role.SECURITY_MANAGER;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewOutcomes;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.security.Role;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.ClosureEvidence;
import com.psc.core.transition.Dimension;
import com.psc.core.transition.EvidenceFacts;
import com.psc.core.transition.Verifications;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import com.psc.core.transition.internal.guard.Proposal;
import com.psc.core.transition.internal.guard.Source;
import com.psc.core.transition.internal.persistence.StatusStore;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Applies decisions on requirement-level review tasks through the transition service: approved
 * not-applicable, verification escalations, finding acceptance and remediation closure. An approval
 * still passes every guard: the rules run again on the evidence as it is now. Approving a
 * verification escalation is the confirmation of a critical result by a second person (G5, ADR-0025
 * amendment 5); it is refused if the evidence or the answers changed since the conclusion.
 */
@Component
class TransitionReviewOutcomes implements ReviewOutcomes {

  private static final Map<ReviewKind, Set<Role>> DECIDERS =
      Map.of(
          ReviewKind.NOT_APPLICABLE_APPROVAL,
          Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR, COMPLIANCE_MANAGER),
          ReviewKind.VERIFICATION_ESCALATION,
          Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR),
          ReviewKind.FINDING_ACCEPTANCE,
          Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR),
          ReviewKind.REMEDIATION_CLOSURE,
          Set.of(INTERNAL_ASSESSOR, EXTERNAL_ASSESSOR, SECURITY_MANAGER, COMPLIANCE_MANAGER));

  private static final Set<String> BEFORE_CONCLUSION =
      Set.of("not_assessed", "assessment_in_progress");

  private final TransitionService transitions;
  private final VersionLookup versions;
  private final StatusStore store;
  private final PackCatalogue catalogue;
  private final ClosureEvidence closures;
  private final EvidenceFacts evidence;
  private final Verifications verifications;

  TransitionReviewOutcomes(
      TransitionService transitions,
      VersionLookup versions,
      StatusStore store,
      PackCatalogue catalogue,
      ClosureEvidence closures,
      EvidenceFacts evidence,
      Verifications verifications) {
    this.transitions = transitions;
    this.versions = versions;
    this.store = store;
    this.catalogue = catalogue;
    this.closures = closures;
    this.evidence = evidence;
    this.verifications = verifications;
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
  public Set<UUID> conflicted(ReviewTasks.Task task) {
    String dimension = task.payload().path("dimension").asString();
    return transitions.conflicted(
        task.versionId(),
        task.subjectRef(),
        dimension,
        task.kind() == ReviewKind.VERIFICATION_ESCALATION);
  }

  @Override
  public Subject describe(ReviewTasks.Task task) {
    VersionContext version = versions.byId(task.versionId()).orElseThrow(ApiException::notFound);
    List<Detail> details = new java.util.ArrayList<>();
    details.add(new Detail("requirement", task.subjectRef()));
    details.add(new Detail("dimension", task.payload().path("dimension").asString()));
    details.add(new Detail("previous_value", task.payload().path("previousValue").asString()));
    details.add(new Detail("proposed_value", task.payload().path("proposedValue").asString()));
    String reason = proposalRationale(task, "");
    if (!reason.isEmpty()) {
      store
          .proposalSource(UUID.fromString(task.payload().path("proposalId").asString()))
          .ifPresent(source -> details.add(new Detail("source", source)));
      details.add(new Detail("reason", reason));
    }
    if (task.kind() == ReviewKind.NOT_APPLICABLE_APPROVAL && !version.immutable()) {
      factsState(task, version).ifPresent(s -> details.add(new Detail("facts_state", s)));
    }
    Optional<OffsetDateTime> byAi = concludedByAi(task);
    if (!version.immutable() && byAi.isPresent()) {
      details.add(new Detail("ai_opinion", opinionOn(task, byAi.get()).orElse("no_opinion")));
    }
    if (task.kind() == ReviewKind.VERIFICATION_ESCALATION && !version.immutable()) {
      for (EvidenceFacts.Shown e : evidence.shown(task.versionId(), task.subjectRef())) {
        details.add(new Detail("evidence", e.file() + " (" + e.version() + ")"));
        details.add(new Detail("trust_level", e.trustLevel()));
        details.add(new Detail("accepted_on", e.acceptedOn().toString()));
        if (!e.answers().isEmpty()) {
          details.add(new Detail("answers", String.join(", ", e.answers())));
        }
        e.from().forEach(d -> details.add(new Detail("evidence_date", d.toString())));
        if (e.differs()) {
          details.add(new Detail("answers_differ", e.file()));
        }
        if (e.unread()) {
          details.add(new Detail("answers_unread", e.file()));
        }
      }
      verifications
          .opinion(task.versionId(), task.subjectRef())
          .filter(o -> byAi.isEmpty())
          .ifPresent(o -> details.add(new Detail("ai_opinion", o)));
      details.add(
          new Detail(
              "evidence_state",
              store.basisUnchanged(proposalId(task)) ? "as_concluded" : "changed_since"));
      details.add(
          new Detail(
              "rules_state",
              packDefective(version)
                  ? "cannot_be_checked"
                  : transitions.stillSufficient(version, task.subjectRef())
                      ? "enough"
                      : "not_enough"));
    }
    if (task.kind() == ReviewKind.REMEDIATION_CLOSURE) {
      details.addAll(closures.describe(task.versionId(), task.subjectRef(), task.reviewId()));
      boolean waits =
          closures
              .reported(task.versionId(), task.subjectRef())
              .filter(r -> r.reviewId().equals(task.reviewId()))
              .isPresent();
      if (waits && !version.immutable()) {
        details.add(
            new Detail(
                "proof_state",
                transitions.proofSuffices(version, task.subjectRef()) ? "enough" : "not_enough"));
        details.add(
            new Detail(
                "tests_again",
                transitions.testedAgain(version, task.subjectRef())
                    ? "tests_done"
                    : "tests_missing"));
      }
    }
    return new Subject(catalogue.titles(version.packVersionId()).get(task.subjectRef()), details);
  }

  /**
   * A conclusion of the AI that no second opinion checked rests on the person alone (exception 1 of
   * the acceptance of P3): the approval says what it rests on.
   */
  @Override
  public boolean approvalNeedsReason(ReviewTasks.Task task) {
    return concludedByAi(task)
        .filter(at -> !opinionOn(task, at).equals(Optional.of("agree")))
        .isPresent();
  }

  private Optional<String> opinionOn(ReviewTasks.Task task, OffsetDateTime proposedAt) {
    return verifications.opinionOn(task.versionId(), task.subjectRef(), proposedAt);
  }

  /** When the AI proposed the conclusion the task is about; empty for a person's. */
  private Optional<OffsetDateTime> concludedByAi(ReviewTasks.Task task) {
    String proposal = task.payload().path("proposalId").asString();
    boolean finding =
        task.kind() == ReviewKind.FINDING_ACCEPTANCE
            || task.kind() == ReviewKind.VERIFICATION_ESCALATION;
    return finding && !proposal.isEmpty()
        ? store.proposedByAi(UUID.fromString(proposal))
        : Optional.empty();
  }

  @Override
  public void apply(ReviewTasks.Task task, boolean approve, String rationale, UUID decidedBy) {
    VersionContext version = versions.byId(task.versionId()).orElseThrow(ApiException::notFound);
    String requirementId = task.subjectRef();
    if (stale(task, requirementId)) {
      // A stale task can be rejected (closing it without effect) but never approved (N4).
      if (approve) {
        throw ApiException.conflict(
            "REVIEW_SUBJECT_CHANGED", "The requirement changed after the task was raised");
      }
      return;
    }
    if (approve && restsOnFacts(task) && !transitions.mayBeNotApplicable(version, requirementId)) {
      // The version is locked: the facts cannot change between this check and the decision.
      throw ApiException.conflict(
          "REVIEW_SUBJECT_CHANGED",
          "The facts behind this proposal changed: the pack's rules no longer lead to it");
    }
    String text = rationale == null || rationale.isBlank() ? "Review decision" : rationale;
    switch (task.kind()) {
      case NOT_APPLICABLE_APPROVAL -> {
        String to = approve ? "not_applicable" : task.payload().path("previousValue").asString();
        String justification = approve ? proposalRationale(task, text) : text;
        TransitionService.Outcome outcome =
            transitions.propose(
                "decideReview",
                version,
                requirementId,
                proposal(Dimension.APPLICABILITY, to, justification, decidedBy, approve),
                null,
                task.reviewId());
        transitions.approval(
            version,
            requirementId,
            outcome.rowVersion(),
            approve ? "accepted" : "rejected",
            proposal(Dimension.APPROVAL, approve ? "accepted" : "rejected", text, decidedBy, false),
            task.reviewId());
      }
      case VERIFICATION_ESCALATION, FINDING_ACCEPTANCE -> {
        if (approve) {
          if (task.kind() == ReviewKind.VERIFICATION_ESCALATION) {
            store.confirm(
                task.versionId(), requirementId, task.reviewId(), proposalId(task), decidedBy);
          }
          // The approval rests on the evidence the escalated proposal cited (review 1.5b re-review
          // 1): G02 requires a citation of the requirement's own evidence. It applies the value
          // that was escalated (G5: satisfied; G16: the AI's proposed conclusion).
          transitions.propose(
              "decideReview",
              version,
              requirementId,
              new Proposal(
                  Dimension.FINDING,
                  approvedValue(task),
                  text,
                  proposalEvidence(task),
                  Source.REVIEW,
                  decidedBy,
                  List.of(),
                  true),
              null,
              task.reviewId());
        }
      }
      case REMEDIATION_CLOSURE -> {
        transitions.propose(
            "decideReview",
            version,
            requirementId,
            proposal(Dimension.REMEDIATION, approve ? "closed" : "open", text, decidedBy, approve),
            null,
            task.reviewId());
        closures.decided(task.versionId(), requirementId, approve, rationale, decidedBy);
        if (approve) {
          judgeAgain(version, requirementId, task.reviewId());
        }
      }
      default -> throw new IllegalStateException("not a requirement review kind: " + task.kind());
    }
  }

  /**
   * What the confirmed facts say of the proposal; of a person's only when they speak against it.
   */
  private Optional<String> factsState(ReviewTasks.Task task, VersionContext version) {
    if (packDefective(version)) {
      return Optional.of("cannot_be_checked");
    }
    if (restsOnFacts(task)) {
      return Optional.of(
          transitions.mayBeNotApplicable(version, task.subjectRef())
              ? "support_it"
              : "no_longer_support_it");
    }
    return transitions.applies(version, task.subjectRef())
        ? Optional.of("speak_against_it")
        : Optional.empty();
  }

  /** The page has to open then as well, so that the task can be rejected. */
  private boolean packDefective(VersionContext version) {
    return catalogue
        .pinned(version.packVersionId())
        .map(PackCatalogue.Pinned::integrityFailed)
        .orElse(true);
  }

  /** The AI's "not applicable" is what the rules said of confirmed facts, and nothing else. */
  private boolean restsOnFacts(ReviewTasks.Task task) {
    String proposalId = task.payload().path("proposalId").asString();
    return task.kind() == ReviewKind.NOT_APPLICABLE_APPROVAL
        && !proposalId.isEmpty()
        && store.proposalSource(UUID.fromString(proposalId)).filter("ai"::equals).isPresent();
  }

  /** An accepted fix is no conclusion: what was concluded before it is open again. */
  private void judgeAgain(VersionContext version, String requirementId, UUID reviewId) {
    var current = store.read(version.versionId(), requirementId).orElseThrow();
    if (BEFORE_CONCLUSION.contains(current.finding())) {
      return;
    }
    transitions.propose(
        "decideReview",
        version,
        requirementId,
        new Proposal(
            Dimension.FINDING,
            "assessment_in_progress",
            "The fix was accepted; the requirement is judged again",
            List.of(),
            Source.CORE,
            null, // Core reopens it: the reviewer concluded nothing and may accept what follows
            List.of(),
            false),
        null,
        reviewId);
  }

  /**
   * True when the requirement no longer holds the value the task was raised for (review M2), or the
   * task predates that record.
   */
  private boolean stale(ReviewTasks.Task task, String requirementId) {
    String dimension = task.payload().path("dimension").asString();
    String escalated = task.payload().path("escalatedValue").asString();
    var current = store.read(task.versionId(), requirementId).orElseThrow(ApiException::notFound);
    String now =
        java.util.Arrays.stream(Dimension.values())
            .filter(d -> d.column().equals(dimension))
            .findFirst()
            .map(current::value)
            .orElse(null);
    return escalated.isEmpty() || !escalated.equals(now);
  }

  private String proposalRationale(ReviewTasks.Task task, String fallback) {
    String proposalId = task.payload().path("proposalId").asString();
    if (proposalId.isEmpty()) {
      return fallback;
    }
    return store.proposalRationale(UUID.fromString(proposalId)).orElse(fallback);
  }

  private static UUID proposalId(ReviewTasks.Task task) {
    return UUID.fromString(task.payload().path("proposalId").asString());
  }

  /** Evidence ids of the escalated proposal (same tenant by RLS, same version and requirement). */
  private List<UUID> proposalEvidence(ReviewTasks.Task task) {
    String proposalId = task.payload().path("proposalId").asString();
    if (proposalId.isEmpty()) {
      return List.of();
    }
    return store.proposalEvidenceIds(
        UUID.fromString(proposalId), task.versionId(), task.subjectRef());
  }

  /** The escalated conclusion an approval applies; only conclusive values are accepted. */
  private static String approvedValue(ReviewTasks.Task task) {
    String proposed = task.payload().path("proposedValue").asString("satisfied");
    if (!java.util.Set.of("satisfied", "not_satisfied", "not_applicable").contains(proposed)) {
      throw ApiException.conflict(
          "REVIEW_SUBJECT_CHANGED", "The escalated value is not a conclusion");
    }
    return proposed;
  }

  private static Proposal proposal(
      Dimension dimension, String value, String rationale, UUID decidedBy, boolean approved) {
    return new Proposal(
        dimension, value, rationale, List.of(), Source.REVIEW, decidedBy, List.of(), approved);
  }
}
