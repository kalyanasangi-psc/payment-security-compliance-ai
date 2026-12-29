package com.psc.core.assessment.internal;

import com.psc.core.assessment.DraftReports;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.ScopeRow;
import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.RulePreviews;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Core-computed exit predicates over business state (LLD section 4, ADR-0025 amendment 1). Each
 * returns its evaluation: {@code met}, {@code not_met} (with a code and message, which blocks the
 * transition) or {@code not_yet_available} (data that later increments produce; recorded, never
 * blocking and never making a requirement more favourable).
 */
@Component
class LifecyclePredicates {

  /** One predicate evaluation, recorded in the lifecycle history. */
  record Evaluation(String predicate, String result, String code, String message) {

    static Evaluation met(String predicate) {
      return new Evaluation(predicate, "met", null, null);
    }

    static Evaluation notYetAvailable(String predicate) {
      return new Evaluation(predicate, "not_yet_available", null, null);
    }

    static Evaluation notMet(String predicate, String code, String message) {
      return new Evaluation(predicate, "not_met", code, message);
    }

    boolean blocks() {
      return "not_met".equals(result);
    }

    Map<String, String> asMap() {
      return code == null
          ? Map.of("predicate", predicate, "result", result)
          : Map.of("predicate", predicate, "result", result, "code", code);
    }
  }

  private static final String REMEDY = "correct the facts or start a new version";

  private final AssessmentStore store;
  private final RequirementStatuses statuses;
  private final ReviewTasks reviews;
  private final DraftReports draftReports;
  private final RulePreviews rules;

  LifecyclePredicates(
      AssessmentStore store,
      RequirementStatuses statuses,
      ReviewTasks reviews,
      DraftReports draftReports,
      RulePreviews rules) {
    this.store = store;
    this.statuses = statuses;
    this.reviews = reviews;
    this.draftReports = draftReports;
    this.rules = rules;
  }

  List<Evaluation> evaluate(VersionRow version, String to) {
    String from = version.lifecycleState();
    List<Evaluation> results = new ArrayList<>();
    switch (from + "->" + to) {
      case "profile_confirmation->scoping" ->
          results.add(profileDecision(version, "approve", "profile_confirmed"));
      case "profile_confirmation->discovery" ->
          results.add(profileDecision(version, "reject", "profile_rejected"));
      case "scoping->scope_review" -> {
        boolean any = !store.liveScopeDecisions(version.versionId()).isEmpty();
        results.add(
            any
                ? Evaluation.met("scope_decisions_proposed")
                : Evaluation.notMet(
                    "scope_decisions_proposed",
                    "LIFECYCLE_NO_SCOPE_DECISIONS",
                    "Propose at least one scope decision first"));
      }
      case "scope_review->applicability" -> {
        results.add(scopeApproved(version));
        results.add(exclusionsHold(version));
      }
      case "applicability->planning" -> {
        Counts counts = statuses.counts(version.versionId());
        results.add(
            counts.undetermined() == 0
                ? Evaluation.met("applicability_resolved")
                : Evaluation.notMet(
                    "applicability_resolved",
                    "LIFECYCLE_APPLICABILITY_UNDETERMINED",
                    counts.undetermined() + " requirement(s) have undetermined applicability"));
        results.add(notApplicableHolds(version));
      }
      case "planning->collection" -> results.add(Evaluation.notYetAvailable("plans_saved"));
      case "collection->testing_authorization" -> {
        Counts counts = statuses.counts(version.versionId());
        results.add(
            counts.testsRequired() > 0
                ? Evaluation.met("tests_planned")
                : Evaluation.notMet(
                    "tests_planned",
                    "LIFECYCLE_NO_TESTS_PLANNED",
                    "No Core-recorded test plan needs authorization"));
      }
      case "collection->validation" -> {
        results.add(Evaluation.notYetAvailable("collection_attempted"));
        results.add(testsAuthorized(version));
        // A permitted test runs first: that way leads over pending_test_results.
        results.add(testsDone(version));
      }
      case "testing_authorization->pending_test_results" -> results.add(testsAuthorized(version));
      case "pending_test_results->validation" -> {
        results.add(testsDone(version));
        // A permission that ended meanwhile leaves a test that was not done.
        results.add(testsAuthorized(version));
      }
      case "verification->gap_analysis" ->
          results.add(Evaluation.notYetAvailable("verifications_recorded"));
      case "reporting->final_review" ->
          results.add(
              draftReports.exists(version.versionId())
                  ? Evaluation.met("draft_report")
                  : Evaluation.notMet(
                      "draft_report",
                      "LIFECYCLE_NO_DRAFT_REPORT",
                      "Create a gap assessment report of the present results first"));
      default -> results.add(Evaluation.met("edge_allowed"));
    }
    return results;
  }

  private Evaluation profileDecision(VersionRow version, String wanted, String predicate) {
    boolean pending =
        reviews.live(version.versionId()).stream()
            .anyMatch(t -> t.kind() == ReviewKind.PROFILE_CONFIRMATION);
    if (pending) {
      return Evaluation.notMet(
          predicate, "LIFECYCLE_PROFILE_NOT_DECIDED", "The profile confirmation review is pending");
    }
    Optional<String> decision =
        reviews.latestDecision(
            version.versionId(), ReviewKind.PROFILE_CONFIRMATION, version.versionId().toString());
    if (decision.isPresent() && decision.get().equals(wanted)) {
      return Evaluation.met(predicate);
    }
    return Evaluation.notMet(
        predicate,
        "LIFECYCLE_PROFILE_NOT_DECIDED",
        "The profile confirmation review must be "
            + ("approve".equals(wanted) ? "approved" : "rejected"));
  }

  private Evaluation scopeApproved(VersionRow version) {
    List<ScopeRow> live = store.liveScopeDecisions(version.versionId());
    if (live.isEmpty()) {
      return Evaluation.notMet(
          "scope_approved", "LIFECYCLE_NO_SCOPE_DECISIONS", "No scope decision exists");
    }
    long pending = live.stream().filter(s -> "pending".equals(s.approvalState())).count();
    long rejected = live.stream().filter(s -> "rejected".equals(s.approvalState())).count();
    if (pending > 0 || rejected > 0) {
      return Evaluation.notMet(
          "scope_approved",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          pending + " exclusion(s) pending and " + rejected + " rejected; revise or approve them");
    }
    return Evaluation.met("scope_approved");
  }

  /** Exclusions the AI proposed rest on facts; if those changed since, they have no basis. */
  Evaluation exclusionsHold(VersionRow version) {
    List<String> excluded =
        store.liveScopeDecisions(version.versionId()).stream()
            .filter(s -> "ai".equals(s.source()) && "out".equals(s.decision()))
            .map(ScopeRow::componentRef)
            .toList();
    long changed =
        rules.scopeOf(AssessmentVersions.context(version), excluded).values().stream()
            .filter(result -> !"investigate".equals(result))
            .count();
    return changed == 0
        ? Evaluation.met("exclusions_supported")
        : Evaluation.notMet(
            "exclusions_supported",
            "LIFECYCLE_FACTS_CHANGED",
            changed + " exclusion(s) no longer follow from the facts; " + REMEDY);
  }

  Evaluation notApplicableHolds(VersionRow version) {
    int changed = rules.withoutBasis(AssessmentVersions.context(version)).size();
    return changed == 0
        ? Evaluation.met("not_applicable_supported")
        : Evaluation.notMet(
            "not_applicable_supported",
            "LIFECYCLE_FACTS_CHANGED",
            changed
                + " requirement(s) marked not applicable no longer follow from the facts; "
                + REMEDY);
  }

  private Evaluation testsDone(VersionRow version) {
    int open = statuses.counts(version.versionId()).testsInProgress();
    return open == 0
        ? Evaluation.met("test_jobs_terminal")
        : Evaluation.notMet(
            "test_jobs_terminal",
            "LIFECYCLE_TESTS_IN_PROGRESS",
            open + " test(s) are permitted or running and not done yet");
  }

  private Evaluation testsAuthorized(VersionRow version) {
    Counts counts = statuses.counts(version.versionId());
    return counts.testsAwaitingAuthorization() == 0
        ? Evaluation.met("tests_authorized_or_blocked")
        : Evaluation.notMet(
            "tests_authorized_or_blocked",
            "LIFECYCLE_TESTS_AWAITING_AUTHORIZATION",
            counts.testsAwaitingAuthorization() + " test(s) await authorization");
  }
}
