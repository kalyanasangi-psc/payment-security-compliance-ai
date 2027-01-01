package com.psc.core.assessment.internal;

import com.psc.core.assessment.DraftReports;
import com.psc.core.assessment.internal.persistence.AssessmentStore;
import com.psc.core.assessment.internal.persistence.AssessmentStore.ScopeRow;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.transition.EvidencePlans;
import com.psc.core.transition.Guardrails;
import com.psc.core.transition.Lifecycle;
import com.psc.core.transition.LifecycleConditions;
import com.psc.core.transition.RequirementStatuses;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.RulePreviews;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Core-computed exit predicates over business state (LLD section 4, ADR-0025 amendments 1 and 7).
 * Each returns its evaluation: {@code met} or {@code not_met} (with a code and message, which
 * blocks the transition). Older history entries also hold {@code not_yet_available}.
 */
@Component
class LifecyclePredicates implements LifecycleConditions {

  /** How many requirements a message names. */
  private static final int NAMED = 10;

  private static final String REMEDY = "correct the facts or start a new version";

  private final AssessmentStore store;
  private final RequirementStatuses statuses;
  private final ReviewTasks reviews;
  private final DraftReports draftReports;
  private final RulePreviews rules;
  private final Guardrails guardrails;
  private final PackCatalogue packs;
  private final EvidencePlans plans;

  LifecyclePredicates(
      AssessmentStore store,
      RequirementStatuses statuses,
      ReviewTasks reviews,
      DraftReports draftReports,
      RulePreviews rules,
      Guardrails guardrails,
      PackCatalogue packs,
      EvidencePlans plans) {
    this.store = store;
    this.statuses = statuses;
    this.reviews = reviews;
    this.draftReports = draftReports;
    this.rules = rules;
    this.guardrails = guardrails;
    this.packs = packs;
    this.plans = plans;
  }

  @Override
  public List<Condition> evaluate(VersionContext version, String to) {
    String from = version.lifecycleState();
    List<Condition> results = new ArrayList<>();
    switch (from + "->" + to) {
      case "profile_confirmation->scoping" ->
          results.add(profileDecision(version, "approve", "profile_confirmed"));
      case "profile_confirmation->discovery" ->
          results.add(profileDecision(version, "reject", "profile_rejected"));
      case "scoping->scope_review" -> {
        boolean any = !store.liveScopeDecisions(version.versionId()).isEmpty();
        results.add(
            any
                ? Condition.met("scope_decisions_proposed")
                : Condition.notMet(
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
                ? Condition.met("applicability_resolved")
                : Condition.notMet(
                    "applicability_resolved",
                    "LIFECYCLE_APPLICABILITY_UNDETERMINED",
                    counts.undetermined() + " requirement(s) have undetermined applicability"));
        results.add(notApplicableHolds(version));
      }
      case "planning->collection" -> {
        results.add(planComplete(version));
        results.add(evidenceAskedFor(version));
      }
      case "collection->testing_authorization" -> {
        Counts counts = statuses.counts(version.versionId());
        results.add(
            counts.testsRequired() > 0
                ? Condition.met("tests_planned")
                : Condition.notMet(
                    "tests_planned",
                    "LIFECYCLE_NO_TESTS_PLANNED",
                    "No Core-recorded test plan needs authorization"));
      }
      case "collection->validation" -> {
        results.add(evidenceAttempted(version));
        results.add(testsAuthorized(version));
        // A permitted test runs first: that way leads over pending_test_results.
        results.add(testsDone(version));
      }
      case "testing_authorization->pending_test_results" -> results.add(testsAuthorized(version));
      case "pending_test_results->validation" -> {
        // The way over the tests is no way around; by now their results are evidence too.
        results.add(evidenceAttempted(version));
        results.add(testsDone(version));
        // A permission that ended meanwhile leaves a test that was not done.
        results.add(testsAuthorized(version));
      }
      case "remediation->validation" -> results.add(evidenceAttempted(version));
      case "verification->gap_analysis" -> results.add(confirmationsDecided(version));
      case "reporting->final_review" ->
          results.add(
              draftReports.exists(version.versionId())
                  ? Condition.met("draft_report")
                  : Condition.notMet(
                      "draft_report",
                      "LIFECYCLE_NO_DRAFT_REPORT",
                      "Create a gap assessment report of the present results first"));
      case Lifecycle.COMPLETED_FROM + "->" + Lifecycle.APPROVED -> {
        guardrails
            .completionBlockers(
                version.versionId(),
                reviews.live(version.versionId()).size(),
                packs.pinned(version.packVersionId()).orElseThrow().version().defective())
            .forEach(b -> results.add(Condition.notMet("G12", b.get("code"), b.get("message"))));
        if (results.isEmpty()) {
          results.add(Condition.met("G12"));
        }
        results.add(exclusionsHold(version));
        results.add(notApplicableHolds(version));
        results.add(planComplete(version));
      }
      default -> results.add(Condition.met("edge_allowed"));
    }
    return results;
  }

  private Condition profileDecision(VersionContext version, String wanted, String predicate) {
    boolean pending =
        reviews.live(version.versionId()).stream()
            .anyMatch(t -> t.kind() == ReviewKind.PROFILE_CONFIRMATION);
    if (pending) {
      return Condition.notMet(
          predicate, "LIFECYCLE_PROFILE_NOT_DECIDED", "The profile confirmation review is pending");
    }
    Optional<String> decision = store.profileAnswer(version.versionId());
    if (decision.isPresent() && decision.get().equals(wanted)) {
      return Condition.met(predicate);
    }
    return Condition.notMet(
        predicate,
        "LIFECYCLE_PROFILE_NOT_DECIDED",
        "The profile confirmation review must be "
            + ("approve".equals(wanted) ? "approved" : "rejected"));
  }

  private Condition scopeApproved(VersionContext version) {
    List<ScopeRow> live = store.liveScopeDecisions(version.versionId());
    if (live.isEmpty()) {
      return Condition.notMet(
          "scope_approved", "LIFECYCLE_NO_SCOPE_DECISIONS", "No scope decision exists");
    }
    long pending = live.stream().filter(s -> "pending".equals(s.approvalState())).count();
    long rejected = live.stream().filter(s -> "rejected".equals(s.approvalState())).count();
    if (pending > 0 || rejected > 0) {
      return Condition.notMet(
          "scope_approved",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          pending + " exclusion(s) pending and " + rejected + " rejected; revise or approve them");
    }
    return Condition.met("scope_approved");
  }

  /** Exclusions the AI proposed rest on facts; if those changed since, they have no basis. */
  private Condition exclusionsHold(VersionContext version) {
    int twice = store.decidedTwice(version.versionId()).size();
    if (twice > 0) {
      return Condition.notMet(
          "exclusions_supported",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          twice
              + " component(s) have two decisions under names that differ in capitals only. Decide"
              + " on them again in scoping; where an exclusion is approved already, this needs a new"
              + " version of the assessment");
    }
    // In scope review, scope_approved already names those that wait or were refused.
    long waiting =
        store.liveScopeDecisions(version.versionId()).stream()
            .filter(s -> Set.of("pending", "rejected").contains(s.approvalState()))
            .count();
    if (waiting > 0 && !"scope_review".equals(version.lifecycleState())) {
      return Condition.notMet(
          "exclusions_supported",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          waiting
              + " exclusion(s) wait for a second person or were refused; decide the open reviews,"
              + " or revise the exclusions in scoping");
    }
    long unapproved = store.exclusionsWithoutApproval(version.versionId());
    if (unapproved > 0) {
      return Condition.notMet(
          "exclusions_supported",
          "LIFECYCLE_SCOPE_NOT_APPROVED",
          unapproved
              + " exclusion(s) have no approval by a second person; this needs a new version of"
              + " the assessment");
    }
    List<String> excluded =
        store.liveScopeDecisions(version.versionId()).stream()
            .filter(s -> "ai".equals(s.source()) && "out".equals(s.decision()))
            .map(ScopeRow::componentRef)
            .toList();
    long changed =
        rules.scopeOf(version, excluded).values().stream()
            .filter(result -> !"investigate".equals(result))
            .count();
    return changed == 0
        ? Condition.met("exclusions_supported")
        : Condition.notMet(
            "exclusions_supported",
            "LIFECYCLE_FACTS_CHANGED",
            changed + " exclusion(s) no longer follow from the facts; " + REMEDY);
  }

  private Condition notApplicableHolds(VersionContext version) {
    int changed = rules.withoutBasis(version).size();
    return changed == 0
        ? Condition.met("not_applicable_supported")
        : Condition.notMet(
            "not_applicable_supported",
            "LIFECYCLE_FACTS_CHANGED",
            changed
                + " requirement(s) marked not applicable no longer follow from the facts; "
                + REMEDY);
  }

  /** Nothing the pinned catalogue asks for is missing in the plan (FR-COV-03). */
  private Condition planComplete(VersionContext version) {
    List<String> missing = plans.missing(version.versionId());
    return missing.isEmpty()
        ? Condition.met("evidence_plan_complete")
        : Condition.notMet(
            "evidence_plan_complete",
            "LIFECYCLE_EVIDENCE_PLAN_INCOMPLETE",
            missing.size()
                + " requirement(s) or testing procedure(s) are missing in the evidence plan: "
                + named(missing)
                + ". Nothing may be left out, so this has to be repaired first");
  }

  private static String named(List<String> ids) {
    return String.join(", ", ids.subList(0, Math.min(NAMED, ids.size())))
        + (ids.size() > NAMED ? " and more" : "");
  }

  /** Somebody asked for evidence, or there is nothing to ask for (ADR-0025 am. 7). */
  private Condition evidenceAskedFor(VersionContext version) {
    return statuses.counts(version.versionId()).evidenceRequested() > 0
            || statuses.evidenceNotRequested(version.versionId()).isEmpty()
        ? Condition.met("plans_saved")
        : Condition.notMet(
            "plans_saved",
            "LIFECYCLE_NO_EVIDENCE_REQUESTED",
            "Ask for evidence first: no requirement that applies has any requested or received");
  }

  private Condition evidenceAttempted(VersionContext version) {
    List<String> left = statuses.evidenceNotRequested(version.versionId());
    if (left.isEmpty()) {
      return Condition.met("collection_attempted");
    }
    return Condition.notMet(
        "collection_attempted",
        "LIFECYCLE_EVIDENCE_NOT_REQUESTED",
        left.size()
            + " requirement(s) without requested or received evidence: "
            + named(left)
            + ". Ask for it, collect it from a connected system, or record under the requirement"
            + " that it is missing");
  }

  /** A critical result waits for the second person; approved or rejected, it is decided. */
  private Condition confirmationsDecided(VersionContext version) {
    long open =
        reviews.live(version.versionId()).stream()
            .filter(t -> t.kind() == ReviewKind.VERIFICATION_ESCALATION)
            .count();
    return open == 0
        ? Condition.met("verifications_recorded")
        : Condition.notMet(
            "verifications_recorded",
            "LIFECYCLE_CONFIRMATIONS_OPEN",
            open + " critical result(s) wait for the confirmation of a second person");
  }

  private Condition testsDone(VersionContext version) {
    int open = statuses.counts(version.versionId()).testsInProgress();
    return open == 0
        ? Condition.met("test_jobs_terminal")
        : Condition.notMet(
            "test_jobs_terminal",
            "LIFECYCLE_TESTS_IN_PROGRESS",
            open + " test(s) are permitted or running and not done yet");
  }

  private Condition testsAuthorized(VersionContext version) {
    Counts counts = statuses.counts(version.versionId());
    return counts.testsAwaitingAuthorization() == 0
        ? Condition.met("tests_authorized_or_blocked")
        : Condition.notMet(
            "tests_authorized_or_blocked",
            "LIFECYCLE_TESTS_AWAITING_AUTHORIZATION",
            counts.testsAwaitingAuthorization() + " test(s) await authorization");
  }
}
